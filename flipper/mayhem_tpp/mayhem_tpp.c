/**
 * Mayhem TPP: the Flipper Zero half of Mayhem's Flipper portal (The Pirates Plunder).
 *
 * The Flipper is only the radio here. Mayhem's own ProtoPirate decoders run in the app, so this app never decodes: it
 * tunes the CC1101, streams every raw level interval to the host and draws what is going on. It adds one CLI command,
 * `tpp`, while it is open, so the host keeps the CLI session it already has (no USB re-enumeration, no protobuf).
 *
 *   tpp info                        -> "TPP mayhem_tpp 1.0 api 87.1 presets ook270,ook650,fsk238,fsk476"
 *   tpp rx <hz> [preset]            -> "Listening at <hz> <preset>. Press CTRL+C to stop" then signed microsecond
 *                                      intervals ("+N" carrier, "-N" none), "r<dBm>" RSSI every 100 ms. While it runs
 *                                      the host may send lines "f <hz>", "p <preset>", "s <text>"; Ctrl+C (0x03) stops.
 *   tpp sweep <start> <stop> <step> -> "w <start> <step> <n> v1 .. vn" (dBm) per sweep until Ctrl+C
 *   tpp show <text>                 -> shows a Mayhem decode on the Flipper screen
 *
 * The interval format is exactly the stock `subghz rx_raw` one, so Mayhem's parser takes both. Receive only: there is
 * no transmit code in this app.
 */
#include <furi.h>
#include <furi_hal.h>
#include <gui/gui.h>
#include <input/input.h>
#include <cli/cli.h>
#include <toolbox/cli/cli_command.h>
#include <toolbox/pipe.h>
#include <notification/notification_messages.h>
#include <lib/subghz/devices/cc1101_configs.h>
#include <lib/subghz/subghz_setting.h>
#include <lib/subghz/subghz_worker.h>
#include <storage/storage.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "mayhem_tpp_icons.h"

#define TPP_VERSION   "1.5"
/* the firmware API this build targets, re-pinned per build (always the latest Momentum release) */
#define TPP_API       "87.1"
#define TPP_CMD       "tpp"
#define GAP_US        100000
#define CLIP_US       1000000
#define MIN_PULSES    24
#define HIST          128
#define SWEEP_MAX     128
#define SPLASH_MS     1900
#define CARD_IN_MS    160
#define BANNER_MS     5000

/* The four stock presets by our short names, plus PresetCustom: any other CC1101 register set, either a preset the
 * firmware defines (its Sub-GHz setting_user, by name) or registers the host sends ("regs:<hex>": address/value pairs,
 * 00 00, then the 8-byte PA table, the layout furi_hal_subghz_load_custom_preset takes). */
typedef enum { PresetOok270, PresetOok650, PresetFsk238, PresetFsk476, PresetCount, PresetCustom = PresetCount } Preset;
static const char* const preset_names[PresetCount] = {"ook270", "ook650", "fsk238", "fsk476"};
static const char* const preset_labels[PresetCount] = {"AM270", "AM650", "FM238", "FM476"};
#define CUSTOM_MAX 160
static uint8_t custom_regs[CUSTOM_MAX];
static char custom_label[16];
static char custom_wire[24];

static const uint8_t* preset_regs(Preset p) {
    switch(p) {
    case PresetCustom: return custom_regs;
    case PresetOok270: return subghz_device_cc1101_preset_ook_270khz_async_regs;
    case PresetFsk238: return subghz_device_cc1101_preset_2fsk_dev2_38khz_async_regs;
    case PresetFsk476: return subghz_device_cc1101_preset_2fsk_dev47_6khz_async_regs;
    default: return subghz_device_cc1101_preset_ook_650khz_async_regs;
    }
}

static const uint32_t local_freqs[] = {315000000, 390000000, 433920000, 868350000, 915000000};
#define LOCAL_FREQ_COUNT (sizeof(local_freqs) / sizeof(local_freqs[0]))

typedef enum { ModeIdle, ModeLocal, ModeHostRx, ModeHostSweep } Mode;

typedef struct {
    FuriMutex* lock;
    FuriStreamBuffer* stream;
    ViewPort* view;
    Gui* gui;
    FuriMessageQueue* input;
    NotificationApp* notify;
    CliRegistry* cli;

    /* radio */
    volatile bool radio_on;
    SubGhzWorker* worker;       /* the firmware's own receive path, exactly as ProtoPirate and Sub-GHz use it */
    uint16_t filter_us;         /* the worker's glitch filter; 0 = by preset (30 us AM, 10 us FM) */
    uint32_t hz;
    Preset preset;
    uint32_t overruns;

    /* shared state, under lock */
    Mode mode;
    float rssi;
    int8_t hist[HIST];          /* RSSI history, dBm + 128 */
    uint8_t hist_head;
    uint8_t sweep_rows[16][SWEEP_MAX]; /* sweep waterfall, dBm + 128 */
    uint8_t sweep_n;
    uint8_t sweep_head;
    uint32_t sweep_start, sweep_step;
    uint32_t bursts;
    uint32_t pulses_now;        /* pulses in the open burst */
    uint32_t last_burst_pulses;
    /* the decode card Mayhem sends: the fob's brand badge (24x24 XBM), make, and two detail lines */
    uint8_t logo[72];
    bool has_logo;
    char title[24];
    char line2[32];
    char line3[32];
    uint32_t card_at;
    uint32_t opened_at;
    uint32_t blink_until;       /* a burst blinks the corner skull; only a decode gets the big skull */
    int squelch;                /* dBm; edges below it are muted (FM noise). -127 = off */
    bool squelch_set;           /* the host picked a level, so a preset change keeps it */
    uint8_t fb[1024];           /* the last frame drawn, streamed to the host as a screen mirror */
    uint32_t fb_seq;
    uint8_t local_freq;

    /* CLI command bookkeeping */
    volatile bool cmd_active;
    volatile bool want_exit;
    volatile bool host_gone;    /* the host closed the link or said "tpp quit": the app closes itself */
} Tpp;

/* ---------------------------------------------------------------- radio */

/*
 * The radio's edges go through the firmware's SubGhzWorker before anything else, the same path ProtoPirate's Flipper
 * app and the Sub-GHz app decode from: it drops the CC1101's sub-30 us glitches and joins repeated levels, which a
 * 2-FSK discriminator produces plenty of. Streaming the raw async edges instead broke FM keys (the Land Rover) apart.
 */
static void worker_pair_cb(void* context, bool level, uint32_t duration) {
    Tpp* app = context;
    if(duration > CLIP_US) duration = CLIP_US;
    int32_t v = level ? (int32_t)duration : -(int32_t)duration;
    if(v == 0) return;
    if(furi_stream_buffer_send(app->stream, &v, sizeof(v), 0) != sizeof(v)) app->overruns++;
}

/** The worker lost edges: hand the decoders an idle gap so they start the next frame clean. */
static void worker_overrun_cb(void* context) {
    Tpp* app = context;
    int32_t v = -(int32_t)CLIP_US;
    furi_stream_buffer_send(app->stream, &v, sizeof(v), 0);
    app->overruns++;
}

static bool preset_fsk(Preset p);

static uint32_t radio_tune(Tpp* app, uint32_t hz, Preset preset) {
    furi_hal_subghz_reset();
    furi_hal_subghz_load_custom_preset(preset_regs(preset));
    uint32_t real = furi_hal_subghz_set_frequency_and_path(hz);
    app->hz = real;
    app->preset = preset;
    return real;
}

static uint32_t radio_start(Tpp* app, uint32_t hz, Preset preset) {
    if(app->radio_on) {
        furi_hal_subghz_stop_async_rx();
        if(subghz_worker_is_running(app->worker)) subghz_worker_stop(app->worker);
        app->radio_on = false;
    } else {
        furi_hal_power_suppress_charge_enter();
    }
    uint32_t real = radio_tune(app, hz, preset);
    furi_hal_gpio_init(&gpio_cc1101_g0, GpioModeInput, GpioPullNo, GpioSpeedLow);
    furi_stream_buffer_reset(app->stream);
    /* ProtoPirate's order: flush, receive, then async capture into the worker */
    furi_hal_subghz_flush_rx();
    furi_hal_subghz_rx();
    /* The worker drops anything shorter than its filter as a glitch. 30 us (ProtoPirate's) suits AM, but on FM the
     * slicer can sit 35 to 50 us off center, which shrinks a fast key's 64 us gaps to under 30 us: the filter then
     * deletes real gaps and joins the marks around them (a Land Rover key's capture showed 3, 6 and 7 half-bit marks
     * and no gap under 40 us). On FM it stays at 10 us so those gaps survive for the app to re-center. */
    subghz_worker_set_filter(app->worker, app->filter_us ? app->filter_us : (preset_fsk(preset) ? 10 : 30));
    furi_hal_subghz_start_async_rx(subghz_worker_rx_callback, app->worker);
    subghz_worker_start(app->worker);
    app->radio_on = true;
    return real;
}

static void radio_stop(Tpp* app) {
    if(!app->radio_on) return;
    furi_hal_subghz_stop_async_rx();
    if(subghz_worker_is_running(app->worker)) subghz_worker_stop(app->worker);
    furi_hal_subghz_sleep();
    furi_hal_power_suppress_charge_exit();
    app->radio_on = false;
}

static void push_rssi(Tpp* app, float rssi) {
    furi_mutex_acquire(app->lock, FuriWaitForever);
    app->rssi = rssi;
    int v = (int)rssi + 128;
    if(v < 0) v = 0;
    if(v > 127) v = 127;
    app->hist[app->hist_head] = (int8_t)v;
    app->hist_head = (app->hist_head + 1) % HIST;
    furi_mutex_release(app->lock);
}

/** Counts bursts for the screen: one burst ends at any interval of GAP_US or more. */
static void track(Tpp* app, int32_t v) {
    uint32_t d = (uint32_t)(v < 0 ? -v : v);
    if(d >= GAP_US) {
        if(app->pulses_now >= MIN_PULSES) {
            furi_mutex_acquire(app->lock, FuriWaitForever);
            app->bursts++;
            app->last_burst_pulses = app->pulses_now;
            app->blink_until = furi_get_tick() + 180;
            furi_mutex_release(app->lock);
            notification_message(app->notify, &sequence_blink_magenta_10);
        }
        app->pulses_now = 0;
    } else {
        app->pulses_now++;
    }
}

static void set_mode(Tpp* app, Mode m) {
    furi_mutex_acquire(app->lock, FuriWaitForever);
    app->mode = m;
    furi_mutex_release(app->lock);
}

static const char* preset_wire(Preset p) { return p == PresetCustom ? custom_wire : preset_names[p]; }
static const char* preset_label(Preset p) { return p == PresetCustom ? custom_label : preset_labels[p]; }

/** Register pairs up to 00 00, plus the PA table: the byte length of a preset, or 0 when it is not one. */
static size_t preset_len(const uint8_t* r, size_t max) {
    for(size_t i = 0; i + 1 < max; i += 2)
        if(r[i] == 0 && r[i + 1] == 0) return i + 2 + 8 <= max ? i + 2 + 8 : 0;
    return 0;
}

/** The value a preset gives one register, or -1. */
static int preset_reg(const uint8_t* r, uint8_t addr) {
    for(size_t i = 0; i + 1 < CUSTOM_MAX && !(r[i] == 0 && r[i + 1] == 0); i += 2)
        if(r[i] == addr) return r[i + 1];
    return -1;
}

/** FM or AM: MDMCFG2's modulation format (3 = ASK/OOK, the rest are FSK kinds). */
static bool preset_fsk(Preset p) {
    if(p == PresetFsk238 || p == PresetFsk476) return true;
    if(p != PresetCustom) return false;
    int m = preset_reg(custom_regs, 0x12);
    return m >= 0 && ((m >> 4) & 7) != 3;
}

static void custom_named(const char* wire, const char* label) {
    strlcpy(custom_wire, wire, sizeof(custom_wire));
    strlcpy(custom_label, label, sizeof(custom_label));
}

static int hexval(char c) {
    if(c >= '0' && c <= '9') return c - '0';
    if(c >= 'a' && c <= 'f') return c - 'a' + 10;
    if(c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

/**
 * One of our four names; "regs:<hex>" (registers from the host); or the name of a preset the firmware defines (its
 * own built-ins and setting_user, so Momentum's and Unleashed's extra presets work by name).
 */
static bool parse_preset(const char* s, Preset* out) {
    for(int i = 0; i < PresetCount; i++)
        if(strcmp(s, preset_names[i]) == 0) {
            *out = (Preset)i;
            return true;
        }
    if(strncmp(s, "regs:", 5) == 0) {
        uint8_t buf[CUSTOM_MAX];
        size_t n = 0;
        for(const char* c = s + 5; c[0] && c[1] && n < sizeof(buf); c += 2) {
            int hi = hexval(c[0]), lo = hexval(c[1]);
            if(hi < 0 || lo < 0) return false;
            buf[n++] = (uint8_t)(hi << 4 | lo);
        }
        if(preset_len(buf, n) != n) return false;
        memset(custom_regs, 0, sizeof(custom_regs));
        memcpy(custom_regs, buf, n);
        /* name it by what it is: FM with its deviation (DEVIATN), or AM */
        char label[16];
        int dv = preset_reg(custom_regs, 0x15);
        bool fm = false;
        int m = preset_reg(custom_regs, 0x12);
        fm = m >= 0 && ((m >> 4) & 7) != 3;
        if(fm && dv >= 0) {
            /* 26 MHz / 2^17 * (8 + M) * 2^E, in tenths of a kHz */
            uint32_t tenths = (uint32_t)((8 + (dv & 7)) << ((dv >> 4) & 7)) * 1984 / 1000;
            snprintf(label, sizeof(label), "FM%lu.%lu", (unsigned long)(tenths / 10), (unsigned long)(tenths % 10));
        } else
            snprintf(label, sizeof(label), fm ? "FM" : "AM");
        custom_named("custom", label);
        *out = PresetCustom;
        return true;
    }
    bool ok = false;
    SubGhzSetting* set = subghz_setting_alloc();
    subghz_setting_load(set, EXT_PATH("subghz/assets/setting_user"));
    int idx = subghz_setting_get_inx_preset_by_name(set, s);
    if(idx >= 0) {
        size_t n = subghz_setting_get_preset_data_size(set, idx);
        uint8_t* d = subghz_setting_get_preset_data(set, idx);
        if(d && n > 0 && n <= CUSTOM_MAX) {
            memset(custom_regs, 0, sizeof(custom_regs));
            memcpy(custom_regs, d, n);
            custom_named(s, s);
            *out = PresetCustom;
            ok = true;
        }
    }
    subghz_setting_free(set);
    return ok;
}

/** FM presets stream the discriminator's noise when nothing is on the air: mute below this unless the host set a level. */
static void default_squelch(Tpp* app) {
    if(!app->squelch_set) app->squelch = preset_fsk(app->preset) ? -88 : -127;
}

static const char b64[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

/** "v<base64 of the 1024-byte frame> ": the screen mirror token (u8g2 pages: byte x + 128*(y/8), bit y%8). */
static void send_frame(Tpp* app, PipeSide* pipe) {
    static char line[2 + 1368 + 4];
    uint8_t fb[1024];
    furi_mutex_acquire(app->lock, FuriWaitForever);
    memcpy(fb, app->fb, sizeof(fb));
    furi_mutex_release(app->lock);
    size_t n = 0;
    line[n++] = 'v';
    for(size_t i = 0; i < sizeof(fb); i += 3) {
        uint32_t w = (uint32_t)fb[i] << 16 | (i + 1 < sizeof(fb) ? (uint32_t)fb[i + 1] << 8 : 0) |
                     (i + 2 < sizeof(fb) ? fb[i + 2] : 0);
        line[n++] = b64[(w >> 18) & 63];
        line[n++] = b64[(w >> 12) & 63];
        line[n++] = i + 1 < sizeof(fb) ? b64[(w >> 6) & 63] : '=';
        line[n++] = i + 2 < sizeof(fb) ? b64[w & 63] : '=';
    }
    line[n++] = ' ';
    line[n++] = '\r';
    line[n++] = '\n';
    pipe_send(pipe, line, n);
}

static int b64val(char c) {
    if(c >= 'A' && c <= 'Z') return c - 'A';
    if(c >= 'a' && c <= 'z') return c - 'a' + 26;
    if(c >= '0' && c <= '9') return c - '0' + 52;
    if(c == '+') return 62;
    if(c == '/') return 63;
    return -1;
}

/** A decode card: [title], two detail lines, and an optional 24x24 XBM badge given as base64 (72 bytes). */
static void show_card(Tpp* app, const char* logo64, const char* title, const char* l2, const char* l3) {
    uint8_t logo[72];
    size_t n = 0;
    uint32_t acc = 0;
    int bits = 0;
    for(const char* c = logo64; c && *c && n < sizeof(logo); c++) {
        int v = b64val(*c);
        if(v < 0) continue;
        acc = (acc << 6) | (uint32_t)v;
        bits += 6;
        if(bits >= 8) {
            bits -= 8;
            logo[n++] = (uint8_t)(acc >> bits);
        }
    }
    furi_mutex_acquire(app->lock, FuriWaitForever);
    app->has_logo = n == sizeof(logo);
    if(app->has_logo) memcpy(app->logo, logo, sizeof(logo));
    strlcpy(app->title, title ? title : "", sizeof(app->title));
    strlcpy(app->line2, l2 ? l2 : "", sizeof(app->line2));
    strlcpy(app->line3, l3 ? l3 : "", sizeof(app->line3));
    app->card_at = furi_get_tick();
    furi_mutex_release(app->lock);
    notification_message(app->notify, &sequence_blink_green_100);
}

/** "d <logo64>|<title>|<line2>|<line3>" (logo may be empty) or plain text for the title alone. */
static void show_banner(Tpp* app, char* text) {
    char* f[4] = {0};
    int k = 0;
    f[k++] = text;
    for(char* c = text; *c && k < 4; c++)
        if(*c == '|') {
            *c = 0;
            f[k++] = c + 1;
        }
    if(k == 1) show_card(app, NULL, text, "", "");
    else show_card(app, f[0], f[1], f[2], f[3]);
}

/* ---------------------------------------------------------------- CLI */

static void out(PipeSide* pipe, const char* s) {
    pipe_send(pipe, s, strlen(s));
}

static void listening_line(Tpp* app, PipeSide* pipe) {
    char line[96];
    snprintf(
        line,
        sizeof(line),
        "Listening at %lu %s. Press CTRL+C to stop\r\n",
        (unsigned long)app->hz,
        preset_wire(app->preset));
    out(pipe, line);
}

/** One control line from the host while a receive runs. */
static void rx_control(Tpp* app, PipeSide* pipe, char* line) {
    if(line[0] == 'f' && line[1] == ' ') {
        uint32_t hz = strtoul(line + 2, NULL, 10);
        if(furi_hal_subghz_is_frequency_valid(hz)) {
            radio_start(app, hz, app->preset);
            listening_line(app, pipe);
        } else
            out(pipe, "\r\nerror: frequency not allowed\r\n");
    } else if(line[0] == 'p' && line[1] == ' ') {
        Preset p;
        if(parse_preset(line + 2, &p)) {
            radio_start(app, app->hz, p);
            default_squelch(app);
            listening_line(app, pipe);
        } else
            out(pipe, "\r\nerror: unknown preset\r\n");
    } else if(line[0] == 's' && line[1] == ' ') {
        show_banner(app, line + 2);
    } else if(line[0] == 'd' && line[1] == ' ') {
        show_banner(app, line + 2);
    } else if(line[0] == 'w' && line[1] == ' ') {
        /* the worker's glitch filter in us ("w 0" = by preset), applied at once */
        app->filter_us = (uint16_t)atoi(line + 2);
        subghz_worker_set_filter(app->worker, app->filter_us ? app->filter_us : (preset_fsk(app->preset) ? 10 : 30));
        char m[40];
        snprintf(m, sizeof(m), "\r\nfilter %u us\r\n", app->filter_us ? app->filter_us : (preset_fsk(app->preset) ? 10 : 30));
        out(pipe, m);
    } else if(line[0] == 'g' && line[1] == ' ') {
        /* squelch in dBm; "g auto" goes back to the preset's default */
        if(strcmp(line + 2, "auto") == 0) {
            app->squelch_set = false;
            default_squelch(app);
        } else {
            app->squelch = atoi(line + 2);
            app->squelch_set = true;
        }
        char m[32];
        snprintf(m, sizeof(m), "\r\nsquelch %d\r\n", app->squelch);
        out(pipe, m);
    }
}

static void cmd_rx(Tpp* app, PipeSide* pipe, uint32_t hz, Preset preset) {
    if(!furi_hal_subghz_is_frequency_valid(hz)) {
        out(pipe, "error: frequency not allowed\r\n");
        return;
    }
    set_mode(app, ModeHostRx);
    radio_start(app, hz, preset);
    default_squelch(app);
    listening_line(app, pipe);
    uint32_t last_gate = 0, hold_until = 0, next_frame = 0, sent_seq = 0;
    bool open = true;
    uint32_t muted_us = 0;
    float rssi_now = -127;

    char buf[256];
    size_t n = 0;
    char ctl[256];
    size_t cn = 0;
    uint32_t next_rssi = 0;
    app->pulses_now = 0;
    bool run = true;
    while(run && !app->want_exit && pipe_state(pipe) == PipeStateOpen) {
        /* host input: Ctrl+C or a control line */
        size_t avail = pipe_bytes_available(pipe);
        while(avail--) {
            char c;
            if(pipe_receive(pipe, &c, 1) != 1) break;
            if(c == 0x03) {
                run = false;
                break;
            }
            if(c == '\r' || c == '\n') {
                if(cn) {
                    ctl[cn] = 0;
                    rx_control(app, pipe, ctl);
                    cn = 0;
                }
            } else if(cn < sizeof(ctl) - 1) {
                ctl[cn++] = c;
            }
        }
        if(!run) break;

        int32_t v;
        /* drain for at most 10 ms: on a noisy FM preset the edges never stop, and the RSSI, the screen mirror and the
           host's control lines below must still get their turn */
        uint32_t drain_from = furi_get_tick();
        while(furi_get_tick() - drain_from < 10 &&
              furi_stream_buffer_receive(app->stream, &v, sizeof(v), n ? 0 : 4) == sizeof(v)) {
            /* the squelch: a fresh RSSI every 4 ms; below the level the edges are noise, muted into one long gap */
            uint32_t t = furi_get_tick();
            if(app->squelch > -127 && t - last_gate >= 4) {
                last_gate = t;
                rssi_now = furi_hal_subghz_get_rssi();
                if(rssi_now >= app->squelch) {
                    hold_until = t + 25;
                    if(!open) {
                        open = true;
                        if(muted_us) {
                            int32_t g = -(int32_t)(muted_us > CLIP_US ? CLIP_US : (muted_us < GAP_US ? GAP_US : muted_us));
                            track(app, g);
                            n += snprintf(buf + n, sizeof(buf) - n, "%ld ", (long)g);
                            muted_us = 0;
                        }
                    }
                } else if(open && t >= hold_until && rssi_now < app->squelch - 4) {
                    open = false;
                }
            } else if(app->squelch <= -127) {
                open = true;
            }
            if(!open) {
                uint32_t d = (uint32_t)(v < 0 ? -v : v);
                muted_us = muted_us + d > CLIP_US ? CLIP_US : muted_us + d;
                continue;
            }
            track(app, v);
            n += snprintf(buf + n, sizeof(buf) - n, "%c%ld ", v > 0 ? '+' : '-', (long)(v > 0 ? v : -v));
            if(n > sizeof(buf) - 24) {
                buf[n++] = '\r';
                buf[n++] = '\n';
                pipe_send(pipe, buf, n);
                n = 0;
            }
        }
        uint32_t now = furi_get_tick();
        if(now >= next_rssi) {
            next_rssi = now + 100;
            float r = furi_hal_subghz_get_rssi();
            push_rssi(app, r);
            n += snprintf(buf + n, sizeof(buf) - n, "r%d ", (int)r);
        }
        if(now >= next_frame) {
            /* the screen mirror, 4 frames a second when it changed */
            next_frame = now + 250;
            if(app->fb_seq != sent_seq) {
                if(n) {
                    buf[n++] = '\r';
                    buf[n++] = '\n';
                    pipe_send(pipe, buf, n);
                    n = 0;
                }
                sent_seq = app->fb_seq;
                send_frame(app, pipe);
            }
        }
        if(n) {
            buf[n++] = '\r';
            buf[n++] = '\n';
            pipe_send(pipe, buf, n);
            n = 0;
        }
    }
    if(pipe_state(pipe) != PipeStateOpen) app->host_gone = true;
    radio_stop(app);
    set_mode(app, ModeIdle);
    out(pipe, "\r\n");
}

static void cmd_sweep(Tpp* app, PipeSide* pipe, uint32_t start, uint32_t stop, uint32_t step) {
    if(step == 0 || stop <= start) {
        out(pipe, "usage: tpp sweep <start_hz> <stop_hz> <step_hz>\r\n");
        return;
    }
    uint32_t count = (stop - start) / step + 1;
    if(count > SWEEP_MAX) count = SWEEP_MAX;
    furi_mutex_acquire(app->lock, FuriWaitForever);
    app->sweep_start = start;
    app->sweep_step = step;
    app->sweep_n = (uint8_t)count;
    app->sweep_head = 0;
    memset(app->sweep_rows, 0, sizeof(app->sweep_rows));
    app->mode = ModeHostSweep;
    furi_mutex_release(app->lock);

    furi_hal_power_suppress_charge_enter();
    furi_hal_subghz_reset();
    furi_hal_subghz_load_custom_preset(preset_regs(PresetOok650));
    uint8_t row[SWEEP_MAX];
    char* line = malloc(16 + count * 5 + 4);
    while(!app->want_exit && !cli_is_pipe_broken_or_is_etx_next_char(pipe)) {
        size_t lcap = 16 + count * 5 + 4;
        size_t n = snprintf(line, lcap, "w %lu %lu %lu", (unsigned long)start, (unsigned long)step, (unsigned long)count);
        for(uint32_t i = 0; i < count; i++) {
            uint32_t f = start + i * step;
            int r = -127;
            if(furi_hal_subghz_is_frequency_valid(f)) {
                furi_hal_subghz_idle();
                furi_hal_subghz_set_frequency_and_path(f);
                furi_hal_subghz_rx();
                furi_delay_us(1500);
                r = (int)furi_hal_subghz_get_rssi();
            }
            int v = r + 128;
            row[i] = (uint8_t)(v < 0 ? 0 : v > 127 ? 127 : v);
            n += snprintf(line + n, lcap - n, " %d", r);
        }
        line[n++] = '\r';
        line[n++] = '\n';
        pipe_send(pipe, line, n);
        furi_mutex_acquire(app->lock, FuriWaitForever);
        memcpy(app->sweep_rows[app->sweep_head], row, count);
        app->sweep_head = (app->sweep_head + 1) % 16;
        furi_mutex_release(app->lock);
    }
    free(line);
    furi_hal_subghz_idle();
    furi_hal_subghz_sleep();
    furi_hal_power_suppress_charge_exit();
    set_mode(app, ModeIdle);
    out(pipe, "\r\n");
}

static void tpp_cli(PipeSide* pipe, FuriString* args, void* context) {
    Tpp* app = context;
    if(app->cmd_active || app->want_exit) {
        out(pipe, "error: busy\r\n");
        return;
    }
    app->cmd_active = true;
    const char* a = furi_string_get_cstr(args);
    char verb[12] = {0};
    char text[200] = {0};
    unsigned long x = 0, y = 0, z = 0;
    sscanf(a, "%11s", verb);

    if(strcmp(verb, "info") == 0) {
        char line[128];
        snprintf(
            line,
            sizeof(line),
            "TPP mayhem_tpp %s api %s presets ook270,ook650,fsk238,fsk476\r\n",
            TPP_VERSION,
            TPP_API);
        out(pipe, line);
    } else if(strcmp(verb, "rx") == 0 && sscanf(a, "%*s %lu %199s", &x, text) >= 1) {
        Preset p = PresetOok650;
        if(text[0] && !parse_preset(text, &p)) {
            out(pipe, "error: unknown preset\r\n");
        } else {
            /* the host owns the radio now: stop a local listen first */
            furi_mutex_acquire(app->lock, FuriWaitForever);
            bool local = app->mode == ModeLocal;
            furi_mutex_release(app->lock);
            if(local) radio_stop(app);
            cmd_rx(app, pipe, (uint32_t)x, p);
        }
    } else if(strcmp(verb, "sweep") == 0 && sscanf(a, "%*s %lu %lu %lu", &x, &y, &z) == 3) {
        furi_mutex_acquire(app->lock, FuriWaitForever);
        bool local = app->mode == ModeLocal;
        furi_mutex_release(app->lock);
        if(local) radio_stop(app);
        cmd_sweep(app, pipe, (uint32_t)x, (uint32_t)y, (uint32_t)z);
    } else if(strcmp(verb, "presets") == 0) {
        /* everything tpp rx takes by name: ours, then every preset the firmware defines */
        out(pipe, "ook270 ook650 fsk238 fsk476");
        SubGhzSetting* set = subghz_setting_alloc();
        subghz_setting_load(set, EXT_PATH("subghz/assets/setting_user"));
        for(size_t i = 0; i < subghz_setting_get_preset_count(set); i++) {
            out(pipe, " ");
            out(pipe, subghz_setting_get_preset_name(set, i));
        }
        subghz_setting_free(set);
        out(pipe, " regs:<hex>\r\n");
    } else if(strcmp(verb, "screen") == 0) {
        send_frame(app, pipe);
    } else if(strcmp(verb, "quit") == 0) {
        /* the host is done: close the app, so the next connect starts it fresh */
        out(pipe, "bye\r\n");
        app->host_gone = true;
    } else if(strcmp(verb, "show") == 0) {
        const char* t = strchr(a, ' ');
        static char tb[160];
        strlcpy(tb, t ? t + 1 : "", sizeof(tb));
        show_banner(app, tb);
        out(pipe, "ok\r\n");
    } else {
        out(pipe, "usage: tpp info | rx <hz> [ook270|ook650|fsk238|fsk476|firmware preset|regs:<hex>] | presets | sweep <start> <stop> <step> | show <text> | screen | quit\r\n");
    }
    app->cmd_active = false;
}

/* ---------------------------------------------------------------- drawing */

static void draw_splash(Canvas* canvas, uint32_t t) {
    /* the skull rises in scanline by scanline, glitches, then the name types out */
    uint32_t rows = t < 650 ? (t * 50) / 650 : 50;
    int jx = 0;
    if(t > 650 && t < 1000) jx = ((t / 40) % 3) - 1;
    canvas_draw_icon(canvas, 32 + jx * 2, 0, &I_tpp_skull_64x50);
    if(rows < 50) {
        canvas_set_color(canvas, ColorWhite);
        canvas_draw_box(canvas, 0, rows, 128, 64 - rows);
        canvas_set_color(canvas, ColorBlack);
        canvas_draw_line(canvas, 20, rows, 107, rows); /* scan beam */
    }
    if(t > 650 && t < 1000) {
        canvas_set_color(canvas, ColorXOR);
        canvas_draw_box(canvas, 0, 10 + (t / 30) % 30, 128, 3);
        canvas_set_color(canvas, ColorBlack);
    }
    if(t > 900) {
        static const char name[] = "THE PIRATES PLUNDER";
        size_t len = strlen(name);
        size_t show = (t - 900) / 30;
        if(show > len) show = len;
        char buf[24];
        memcpy(buf, name, show);
        buf[show] = 0;
        canvas_set_font(canvas, FontSecondary);
        canvas_draw_str_aligned(canvas, 64, 63, AlignCenter, AlignBottom, buf);
    }
}

static void draw_radar(Canvas* canvas, int cx, int cy, int r, uint32_t t) {
    canvas_draw_circle(canvas, cx, cy, r);
    canvas_draw_circle(canvas, cx, cy, r / 2);
    canvas_draw_dot(canvas, cx, cy);
    /* a sweeping arm from a 16-step table */
    static const int8_t dx[16] = {0, 38, 71, 92, 100, 92, 71, 38, 0, -38, -71, -92, -100, -92, -71, -38};
    static const int8_t dy[16] = {-100, -92, -71, -38, 0, 38, 71, 92, 100, 92, 71, 38, 0, -38, -71, -92};
    int i = (t / 80) % 16;
    canvas_draw_line(canvas, cx, cy, cx + dx[i] * r / 100, cy + dy[i] * r / 100);
    int j = (i + 15) % 16;
    canvas_draw_line(canvas, cx, cy, cx + dx[j] * (r - 2) / 100, cy + dy[j] * (r - 2) / 100);
}

static void draw_header(Canvas* canvas, Tpp* app, uint32_t now, const char* mode) {
    /* the corner skull shakes on a strong signal and blinks on each burst; nothing ever covers the readout */
    int jitter = (app->rssi > -65.0f) ? (int)((now / 50) % 3) - 1 : 0;
    canvas_draw_icon(canvas, 0 + jitter, 0, &I_tpp_skull_30x24);
    if(now < app->blink_until) {
        canvas_set_color(canvas, ColorXOR);
        canvas_draw_box(canvas, 0, 0, 31, 24);
        canvas_set_color(canvas, ColorBlack);
    }
    char f[24];
    snprintf(f, sizeof(f), "%lu.%02lu", (unsigned long)(app->hz / 1000000), (unsigned long)((app->hz / 10000) % 100));
    canvas_set_font(canvas, FontPrimary);
    canvas_draw_str(canvas, 33, 10, f);
    int x = 33 + canvas_string_width(canvas, f) + 5;
    canvas_set_font(canvas, FontSecondary);
    canvas_draw_str(canvas, x, 10, preset_label(app->preset));
    char b[40];
    snprintf(b, sizeof(b), "%s %lu  %ddBm", mode, (unsigned long)app->bursts, (int)app->rssi);
    canvas_draw_str(canvas, 33, 21, b);
}

static void draw_waterfall(Canvas* canvas, Tpp* app) {
    /* RSSI history as a filled trace, newest on the right, -110..-30 dBm across 36 px */
    const int top = 26, h = 36;
    canvas_draw_frame(canvas, 0, top - 1, 128, h + 2);
    for(int x = 0; x < HIST - 2; x++) {
        int v = app->hist[(app->hist_head + x) % HIST] - 128; /* dBm */
        int y = (v + 110) * h / 80;
        if(y < 0) y = 0;
        if(y > h) y = h;
        if(y > 0) {
            /* solid core, dithered halo: reads like a waterfall on 1 bit */
            canvas_draw_line(canvas, x + 1, top + h - y, x + 1, top + h - 1);
        }
    }
    /* noise floor tick marks */
    for(int x = 4; x < 128; x += 8) canvas_draw_dot(canvas, x, top + h - 1 - (50 * h / 80));
}

static void draw_sweep(Canvas* canvas, Tpp* app) {
    const int top = 25;
    int n = app->sweep_n;
    if(n == 0) return;
    /* the newest sweep as a spectrum line on top, the older ones as a 1-bit waterfall below */
    uint8_t* cur = app->sweep_rows[(app->sweep_head + 15) % 16];
    int px = 0;
    int py = 0;
    for(int i = 0; i < n; i++) {
        int x = i * 127 / (n > 1 ? n - 1 : 1);
        int v = cur[i] - 128;
        int y = top + 18 - ((v + 110) * 18 / 80);
        if(y < top) y = top;
        if(y > top + 18) y = top + 18;
        if(i) canvas_draw_line(canvas, px, py, x, y);
        px = x;
        py = y;
    }
    for(int r = 0; r < 15; r++) {
        uint8_t* row = app->sweep_rows[(app->sweep_head + 15 - 1 - r + 16) % 16];
        int y = top + 20 + r;
        for(int i = 0; i < n; i++) {
            int v = row[i] - 128;
            int x0 = i * 128 / n, x1 = (i + 1) * 128 / n;
            for(int x = x0; x < x1; x++) {
                bool on = v > -70 || (v > -85 && ((x + y) & 1)) || (v > -95 && ((x + y) % 4 == 0));
                if(on) canvas_draw_dot(canvas, x, y);
            }
        }
    }
}

/** The GUI hands every committed frame here (the whole real screen): kept for the host's screen mirror. */
static void fb_cb(uint8_t* data, size_t size, CanvasOrientation orientation, void* context) {
    UNUSED(orientation);
    Tpp* app = context;
    if(size > sizeof(app->fb)) size = sizeof(app->fb);
    memcpy(app->fb, data, size);
    app->fb_seq++;
}

static void draw_cb(Canvas* canvas, void* context) {
    Tpp* app = context;
    furi_mutex_acquire(app->lock, FuriWaitForever);
    uint32_t now = furi_get_tick();
    uint32_t t = now - app->opened_at;
    canvas_clear(canvas);

    if(t < SPLASH_MS) {
        draw_splash(canvas, t);
        furi_mutex_release(app->lock);
        return;
    }

    if(app->mode == ModeIdle) {
        canvas_draw_icon(canvas, 0, 0, &I_tpp_skull_30x24);
        canvas_set_font(canvas, FontPrimary);
        canvas_draw_str(canvas, 34, 11, "MAYHEM LINK");
        canvas_set_font(canvas, FontSecondary);
        static const char* dots[4] = {"", ".", "..", "..."};
        char w[32];
        snprintf(w, sizeof(w), "Waiting for Mayhem%s", dots[(now / 400) % 4]);
        canvas_draw_str(canvas, 34, 22, w);
        draw_radar(canvas, 104, 44, 17, now);
        canvas_draw_str(canvas, 0, 38, "Plug into Mayhem");
        canvas_draw_str(canvas, 0, 48, "OK  listen here");
        canvas_draw_str(canvas, 0, 58, "Back  exit");
        if(app->bursts) {
            char b[24];
            snprintf(b, sizeof(b), "%lu caught", (unsigned long)app->bursts);
            canvas_draw_str_aligned(canvas, 104, 64, AlignCenter, AlignBottom, b);
        }
    } else if(app->mode == ModeHostSweep) {
        draw_header(canvas, app, now, "SCAN");
        draw_sweep(canvas, app);
    } else {
        draw_header(canvas, app, now, app->mode == ModeHostRx ? "LINK" : "SOLO");
        draw_waterfall(canvas, app);
        if(app->mode == ModeLocal) {
            canvas_set_font(canvas, FontSecondary);
            canvas_draw_str(canvas, 2, 63, "<> band  ^v mod  OK stop");
        }
    }

    /* a decode: a card slides up over the trace, badge on the left, what Mayhem read on the right */
    uint32_t age = now - app->card_at;
    if(app->card_at && age < BANNER_MS && app->mode != ModeIdle) {
        int h = 40;
        int y = 64 - h;
        if(age < CARD_IN_MS) y = 64 - (int)(h * age / CARD_IN_MS);
        if(age > BANNER_MS - CARD_IN_MS) y = 64 - (int)(h * (BANNER_MS - age) / CARD_IN_MS);
        canvas_set_color(canvas, ColorWhite);
        canvas_draw_box(canvas, 0, y, 128, h);
        canvas_set_color(canvas, ColorBlack);
        canvas_draw_rframe(canvas, 0, y, 128, h, 3);
        int tx = 6;
        if(app->has_logo) {
            canvas_draw_rframe(canvas, 4, y + 6, 28, 28, 3);
            canvas_draw_xbm(canvas, 6, y + 8, 24, 24, app->logo);
            tx = 37;
        }
        canvas_set_font(canvas, FontPrimary);
        canvas_draw_str(canvas, tx, y + 13, app->title);
        canvas_set_font(canvas, FontSecondary);
        canvas_draw_str(canvas, tx, y + 24, app->line2);
        canvas_draw_str(canvas, tx, y + 34, app->line3);
    }
    furi_mutex_release(app->lock);
}

static void input_cb(InputEvent* event, void* context) {
    Tpp* app = context;
    furi_message_queue_put(app->input, event, 0);
}

/* ---------------------------------------------------------------- app */

static void local_start(Tpp* app) {
    radio_start(app, local_freqs[app->local_freq], app->preset);
    default_squelch(app);
    app->pulses_now = 0;
    set_mode(app, ModeLocal);
}

int32_t mayhem_tpp_app(void* p) {
    UNUSED(p);
    Tpp* app = malloc(sizeof(Tpp));
    memset(app, 0, sizeof(Tpp));
    app->lock = furi_mutex_alloc(FuriMutexTypeNormal);
    app->stream = furi_stream_buffer_alloc(sizeof(int32_t) * 2048, sizeof(int32_t));
    app->worker = subghz_worker_alloc();
    subghz_worker_set_pair_callback(app->worker, worker_pair_cb);
    subghz_worker_set_overrun_callback(app->worker, worker_overrun_cb);
    subghz_worker_set_context(app->worker, app);
    app->input = furi_message_queue_alloc(8, sizeof(InputEvent));
    app->notify = furi_record_open(RECORD_NOTIFICATION);
    app->hz = 433920000;
    app->preset = PresetOok650;
    app->local_freq = 2;
    app->rssi = -127;
    for(int i = 0; i < HIST; i++) app->hist[i] = 1;
    app->opened_at = furi_get_tick();

    app->view = view_port_alloc();
    view_port_draw_callback_set(app->view, draw_cb, app);
    view_port_input_callback_set(app->view, input_cb, app);
    app->gui = furi_record_open(RECORD_GUI);
    gui_add_view_port(app->gui, app->view, GuiLayerFullscreen);
    gui_add_framebuffer_callback(app->gui, fb_cb, app);

    app->cli = furi_record_open(RECORD_CLI);
    cli_registry_add_command_ex(app->cli, TPP_CMD, CliCommandFlagParallelSafe, tpp_cli, app, 3 * 1024);

    notification_message(app->notify, &sequence_blink_magenta_100);
    notification_message(app->notify, &sequence_single_vibro);

    bool running = true;
    uint32_t next_rssi = 0;
    while(running) {
        if(app->host_gone && !app->cmd_active) break;
        InputEvent ev;
        if(furi_message_queue_get(app->input, &ev, 33) == FuriStatusOk) {
            Mode m = app->mode;
            if(ev.type == InputTypeShort || ev.type == InputTypeRepeat) {
                if(ev.key == InputKeyBack) {
                    running = false;
                } else if(ev.key == InputKeyOk && ev.type == InputTypeShort) {
                    if(m == ModeIdle) local_start(app);
                    else if(m == ModeLocal) {
                        radio_stop(app);
                        set_mode(app, ModeIdle);
                    }
                } else if(m == ModeLocal && (ev.key == InputKeyLeft || ev.key == InputKeyRight)) {
                    app->local_freq = (app->local_freq + (ev.key == InputKeyRight ? 1 : LOCAL_FREQ_COUNT - 1)) %
                                      LOCAL_FREQ_COUNT;
                    local_start(app);
                } else if(m == ModeLocal && (ev.key == InputKeyUp || ev.key == InputKeyDown)) {
                    int cur = app->preset == PresetCustom ? 0 : (int)app->preset;
                    app->preset = (Preset)((cur + (ev.key == InputKeyUp ? 1 : PresetCount - 1)) % PresetCount);
                    local_start(app);
                }
            }
        }
        if(app->mode == ModeLocal) {
            int32_t v;
            bool loud = app->squelch <= -127 || app->rssi >= app->squelch;
            while(furi_stream_buffer_receive(app->stream, &v, sizeof(v), 0) == sizeof(v))
                if(loud) track(app, v);
            uint32_t now = furi_get_tick();
            if(now >= next_rssi) {
                next_rssi = now + 100;
                push_rssi(app, furi_hal_subghz_get_rssi());
            }
        }
        view_port_update(app->view);
    }

    /* stop a host command first: it runs on the CLI's thread and uses this memory */
    app->want_exit = true;
    for(int i = 0; i < 500 && app->cmd_active; i++) furi_delay_ms(10);
    cli_registry_delete_command(app->cli, TPP_CMD);
    furi_record_close(RECORD_CLI);
    bool stuck = app->cmd_active;
    if(app->mode == ModeLocal) radio_stop(app);

    gui_remove_framebuffer_callback(app->gui, fb_cb, app);
    gui_remove_view_port(app->gui, app->view);
    view_port_free(app->view);
    furi_record_close(RECORD_GUI);
    furi_record_close(RECORD_NOTIFICATION);
    furi_message_queue_free(app->input);
    if(stuck) return 0; /* a host command never let go: leak its memory rather than free it under it */
    subghz_worker_free(app->worker);
    furi_stream_buffer_free(app->stream);
    furi_mutex_free(app->lock);
    free(app);
    return 0;
}
