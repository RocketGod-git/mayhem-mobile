// CrowLink firmware for the Evil Crow RF V2 (ESP32 + two CC1101 sub-GHz transceivers).
//
// Our own clean-room control firmware. The app drives the board over USB serial with the
// CrowLink line protocol (see PROTOCOL.md); BLE (Nordic UART) rides the same stream next.
// The CC1101 chip is driven through the public MIT SmartRC-CC1101-Driver-Lib library only;
// none of the Evil Crow application firmware is used or copied.
//
// Two independent radios (0 = module A, 1 = module B), each its own driver instance on the
// shared SPI bus with its own chip select. Either can receive or transmit on its own
// frequency, so the host can watch on one while transmitting on the other. Raw capture is
// OOK edge timing in signed microseconds (Flipper RAW_Data convention), so the app turns a
// capture straight into a .sub with no conversion.

#include <Arduino.h>
#include <ELECHOUSE_CC1101_SRC_DRV.h>   // -> SmartRC_CC1101 (v3 driver)

#define FW_VERSION "0.2.5"

// ---- Evil Crow RF V2 pin map (verified from the board's published firmware) ---------------
static const uint8_t PIN_SCK  = 14;      // shared SPI
static const uint8_t PIN_MISO = 12;
static const uint8_t PIN_MOSI = 13;
static const uint8_t CS[2]   = { 5, 27 };   // chip select per radio
static const uint8_t GDO0[2] = { 2, 25 };   // TX async data (ESP drives / bitbangs)
static const uint8_t GDO2[2] = { 4, 26 };   // RX async data (ESP reads via interrupt)

SmartRC_CC1101 radio[2];

// ---- Raw capture -------------------------------------------------------------------------
static const uint32_t GAP_US    = 15000;    // idle this long ends a burst
static const uint16_t MIN_EDGES = 16;       // shorter bursts are noise, dropped
static const uint16_t MAX_EDGES = 1024;     // cap per burst
static const int32_t  MAX_DUR_US = 1000000; // clamp absurd single durations

struct Capture {
  volatile int32_t  buf[MAX_EDGES];
  volatile uint16_t count;
  volatile uint32_t lastEdgeUs;
  volatile bool     have;     // have a lastEdge reference yet
  bool              active;   // RX running on this radio
  volatile bool     sq;       // squelch: keep edges only while GDO0 (carrier sense) is high
};
static Capture cap[2];

// ---- RSSI sweep (the waterfall) ----------------------------------------------------------
// A CC1101 is not an SDR, but its RSSI register reads fast, so sweeping a band channel by channel and streaming the
// signal strength makes a real (coarse) sub-GHz waterfall. One sweep per loop; the host draws each row.
struct Scan { bool on; long start; long step; int n; uint16_t settleUs; };
static Scan scn[2];
// Per-channel synthesizer calibration, measured once when a scan starts, so each hop is a register write instead of
// an ~800 us recalibration: FREQ2, FREQ1, FREQ0, FSCTRL0, TEST0, FSCAL3, FSCAL2, FSCAL1.
static const int SCAN_MAX = 128;
static uint8_t scanCal[2][SCAN_MAX][8];

// CC1101 registers used directly by the sweep and the idle state.
static const uint8_t R_IOCFG0 = 0x02, R_FREQ2 = 0x0D, R_FREQ1 = 0x0E, R_FREQ0 = 0x0F, R_MDMCFG4 = 0x10,
                     R_FSCTRL0 = 0x0C, R_MCSM0 = 0x18, R_AGCCTRL2 = 0x1B, R_FSCAL3 = 0x23, R_FSCAL2 = 0x24,
                     R_FSCAL1 = 0x25, R_TEST0 = 0x2E, R_MARCSTATE = 0x35, R_AGCCTRL1 = 0x17;
static const uint8_t S_SCAL = 0x33, S_SRX = 0x34, S_SIDLE = 0x36;
static const uint8_t MARC_IDLE = 0x01, MARC_RX = 0x0D;

// ---- Jammer (clean-room port of RocketGod's Flipper RF jammer: github.com/RocketGod-git/flipper-zero-rf-jammer) ----
// The Flipper has one CC1101; the Evil Crow has two, so each radio jams on its own and the two can cover the same or
// different frequencies and modes at once. Each mode is a CC1101 modulation plus a repeating byte pattern streamed
// continuously. The deviations and data rates match the Flipper preset names; the bench may tune them on air.
enum JamMode {
  J_OOK650, J_2FSK238, J_2FSK476, J_MSK, J_GFSK, J_BRUTE,
  J_SINE, J_SQUARE, J_SAWTOOTH, J_WHITE, J_TRIANGLE, J_CHIRP, J_GAUSS, J_BURST, J_COUNT
};
static const char *JAM_NAMES[J_COUNT] = {
  "ook650", "2fsk238", "2fsk476", "msk", "gfsk", "bruteforce",
  "sine", "square", "sawtooth", "whitenoise", "triangle", "chirp", "gaussian", "burst"
};
struct Jam { bool on; uint8_t mode; };
static Jam jm[2];
static uint8_t jamBuf[2][60];           // per-radio pattern chunk, streamed over and over
static void jamExit(uint8_t r);         // used by startRx/txRaw below; defined after stopRx

static inline void edge(uint8_t r) {
  uint32_t now = micros();
  // Squelched: an FSK demodulator outputs noise edges nonstop with no signal, which filled every burst to MAX_EDGES
  // and the serial link with noise, so most of a real frame was dropped while noise printed. Outside carrier sense
  // the edge is discarded and the timing reference reset, so the next real edge starts clean.
  if (cap[r].sq && !digitalRead(GDO0[r])) { cap[r].have = false; return; }
  uint8_t lvl = (uint8_t)digitalRead(GDO2[r]);   // level AFTER this transition
  if (!cap[r].have) { cap[r].have = true; cap[r].lastEdgeUs = now; return; }
  int32_t dur = (int32_t)(now - cap[r].lastEdgeUs);
  if (dur > MAX_DUR_US) dur = MAX_DUR_US;
  uint8_t endedHigh = !lvl;                       // segment just ended was the opposite level
  if (cap[r].count < MAX_EDGES) cap[r].buf[cap[r].count++] = endedHigh ? dur : -dur;
  cap[r].lastEdgeUs = now;
}
static void IRAM_ATTR isr0() { edge(0); }
static void IRAM_ATTR isr1() { edge(1); }

// ---- Radio config state ------------------------------------------------------------------
static const int8_t SQ_OFF = -128;
struct RadioCfg {
  float    mhz   = 433.92f;
  uint8_t  mod   = 2;       // 0 2-FSK,1 GFSK,2 ASK/OOK,3 4-FSK,4 MSK
  float    drate = 5.0f;    // kBaud
  float    rxbw  = 203.0f;  // kHz
  float    dev   = 47.0f;   // kHz
  int      pa    = 12;      // dBm; max by default (owner rule: always max TX power)
  int8_t   sq    = SQ_OFF;  // RX squelch: carrier-sense threshold in dB vs the AGC target (-7..7), or SQ_OFF
  bool     present = false;
};
static RadioCfg rc[2];

static void applyCfg(uint8_t r) {
  radio[r].setCCMode(0);                 // raw / async serial (IOCFG2=GDO2 data out, PKTCTRL0=0x32)
  radio[r].setModulation(rc[r].mod);
  radio[r].setMHZ(rc[r].mhz);
  radio[r].setDRate(rc[r].drate);
  radio[r].setRxBW(rc[r].rxbw);
  radio[r].setDeviation(rc[r].dev);
  radio[r].setPA(rc[r].pa);
}

// Idle a radio with GDO0 tri-stated. In raw mode GDO0 is a CC1101 output, and radio 0's GDO0 is the ESP32's GPIO2
// boot strap: left driven high, it survives an ESP32 reset (the CC1101 stays powered) and the ROM then cannot reach
// the flash in download mode, so the board could not be reflashed after CrowLink had run. RX/TX call applyCfg()
// (setCCMode) first, which restores IOCFG0 for capture/transmit, so this only affects the idle state.
static void idleRadio(uint8_t r) {
  radio[r].setSidle();
  radio[r].SpiWriteReg(R_IOCFG0, 0x2E);
}

static uint8_t marc(uint8_t r) { return radio[r].SpiReadStatus(R_MARCSTATE) & 0x1F; }
static bool waitMarc(uint8_t r, uint8_t state, uint32_t timeoutUs) {
  uint32_t t0 = micros();
  while (marc(r) != state) { if (micros() - t0 > timeoutUs) return false; delayMicroseconds(10); }
  return true;
}

// Sweep settings, measured on the bench: the driver's AGCCTRL2=0xC7 locks out the top DVGA gain steps, and after each
// SRX the RSSI then starts near -76 dBm and takes 20+ ms to fall to the real floor (a flat, fake waterfall). Full gain
// (AGCCTRL2=0x07) plus a fast modem rate (DRATE_E=12) gives a settled RSSI ~300 us after entering RX. Autocal is off
// during the sweep because every channel is pre-calibrated in scanEnter().
static void scanEnter(uint8_t r) {
  Scan &sc = scn[r];
  radio[r].SpiWriteReg(R_AGCCTRL2, 0x07);
  radio[r].SpiWriteReg(R_MDMCFG4, (radio[r].SpiReadReg(R_MDMCFG4) & 0xF0) | 0x0C);
  radio[r].SpiWriteReg(R_MCSM0, 0x08);
  radio[r].SpiWriteReg(R_IOCFG0, 0x2E);           // GDO0 unused while scanning
  for (int i = 0; i < sc.n; i++) {
    radio[r].setSidle();
    waitMarc(r, MARC_IDLE, 2000);
    radio[r].setMHZ((sc.start + (long)i * sc.step) / 1000000.0f);   // FREQ + the driver's per-band FSCTRL0/TEST0
    radio[r].SpiStrobe(S_SCAL);
    waitMarc(r, MARC_IDLE, 3000);
    uint8_t *c = scanCal[r][i];
    c[0] = radio[r].SpiReadReg(R_FREQ2);   c[1] = radio[r].SpiReadReg(R_FREQ1); c[2] = radio[r].SpiReadReg(R_FREQ0);
    c[3] = radio[r].SpiReadReg(R_FSCTRL0); c[4] = radio[r].SpiReadReg(R_TEST0);
    c[5] = radio[r].SpiReadReg(R_FSCAL3);  c[6] = radio[r].SpiReadReg(R_FSCAL2); c[7] = radio[r].SpiReadReg(R_FSCAL1);
  }
  radio[r].setSidle();
}

// Leave sweep mode: driver defaults back (AGC, autocal) and the radio's normal config, then idle.
static void scanExit(uint8_t r) {
  scn[r].on = false;
  radio[r].SpiWriteReg(R_AGCCTRL2, 0xC7);
  radio[r].SpiWriteReg(R_MCSM0, 0x18);
  applyCfg(r);
  idleRadio(r);
}

// Configure radio r for capture and start it. With squelch on, GDO0 becomes the CC1101's carrier-sense output
// (IOCFG0 0x0E) and AGCCTRL1's absolute threshold sets how far above the AGC target a signal must be. GDO0 is an
// input to the ESP32 while receiving; idleRadio() tri-states it again (radio 0's GDO0 is the GPIO2 boot strap).
static void rxArm(uint8_t r) {
  applyCfg(r);
  bool sq = rc[r].sq != SQ_OFF;
  radio[r].SpiWriteReg(R_AGCCTRL1, sq ? (uint8_t)(0x40 | (rc[r].sq & 0x0F)) : 0x40);
  if (sq) { radio[r].SpiWriteReg(R_IOCFG0, 0x0E); pinMode(GDO0[r], INPUT); }
  radio[r].SetRx();
  cap[r].count = 0; cap[r].have = false; cap[r].sq = sq;
  pinMode(GDO2[r], INPUT);
  attachInterrupt(digitalPinToInterrupt(GDO2[r]), r == 0 ? isr0 : isr1, CHANGE);
}

static void startRx(uint8_t r) {
  if (scn[r].on) scanExit(r);
  if (jm[r].on) jamExit(r);
  rxArm(r);
  cap[r].active = true;
}

static void stopRx(uint8_t r) {
  detachInterrupt(digitalPinToInterrupt(GDO2[r]));
  cap[r].active = false;
  idleRadio(r);
}

// Build the 60-byte pattern for a jam mode (RocketGod's Flipper patterns, one CC1101 FIFO chunk, streamed over and over).
static void jamPattern(uint8_t r, uint8_t mode) {
  uint8_t *b = jamBuf[r]; const int N = 60;
  switch (mode) {
    case J_OOK650: case J_BRUTE:   memset(b, 0xFF, N); break;
    case J_2FSK238: case J_2FSK476: for (int i = 0; i < N; i++) b[i] = (i & 1) ? 0x55 : 0xAA; break;
    case J_MSK: case J_GFSK: case J_WHITE: for (int i = 0; i < N; i++) b[i] = (uint8_t)random(256); break;
    case J_SQUARE:   for (int i = 0; i < N; i++) b[i] = (i & 1) ? 0x00 : 0xFF; break;
    case J_SAWTOOTH: for (int i = 0; i < N; i++) b[i] = (uint8_t)(255 * i / N); break;
    case J_SINE:     for (int i = 0; i < N; i++) b[i] = (uint8_t)(127.0f * sinf(6.2831853f * i / N) + 128.0f); break;
    case J_TRIANGLE: for (int i = 0; i < N; i++) b[i] = (i < N / 2) ? (uint8_t)(i * 255 / (N / 2)) : (uint8_t)(255 - (i * 255 / (N / 2))); break;
    case J_CHIRP:    for (int i = 0; i < N; i++) b[i] = (uint8_t)(127.0f * sinf(6.2831853f * i * (1.0f + (float)i / N)) + 128.0f); break;
    case J_GAUSS:    for (int i = 0; i < N; i++) {
        float u1 = random(1, 10001) / 10000.0f, u2 = random(0, 10001) / 10000.0f;
        b[i] = (uint8_t)(127.0f * sqrtf(-2.0f * logf(u1)) * cosf(6.2831853f * u2) + 128.0f);
      } break;
    case J_BURST:    for (int i = 0; i < N; i++) b[i] = (i % 10 == 0) ? 0xFF : 0x00; break;
    default:         memset(b, 0xFF, N); break;
  }
}

// Modulation + deviation/data rate per mode, matching the Flipper preset names. Waveform modes ride the OOK preset.
static void jamConfig(uint8_t r, uint8_t mode) {
  switch (mode) {
    case J_2FSK238: radio[r].setModulation(0); radio[r].setDeviation(2.38f); radio[r].setDRate(4.8f);   break;
    case J_2FSK476: radio[r].setModulation(0); radio[r].setDeviation(47.6f); radio[r].setDRate(4.8f);   break;
    case J_MSK:     radio[r].setModulation(4); radio[r].setDRate(99.97f);                               break;
    case J_GFSK:    radio[r].setModulation(1); radio[r].setDeviation(47.6f); radio[r].setDRate(9.99f);  break;
    default:        radio[r].setModulation(2); radio[r].setDRate(3.79f);                                break;  // OOK
  }
}

// Start jamming radio r in a mode: continuous pattern TX until JAMSTOP/IDLE. Packet/FIFO mode so SendData streams it.
// Per radio, so the two CC1101s can jam the same or different frequencies and modes at once.
static void jamEnter(uint8_t r, uint8_t mode) {
  if (cap[r].active) stopRx(r);
  if (scn[r].on) scanExit(r);
  jm[r].mode = mode;
  radio[r].setCCMode(1);
  jamConfig(r, mode);
  radio[r].setMHZ(rc[r].mhz);
  radio[r].setPA(12);                 // always max TX power
  jamPattern(r, mode);
  jm[r].on = true;
}

// Stop jamming: driver back to the radio's normal config, GDO0 tri-stated (keeps the board reflashable).
static void jamExit(uint8_t r) {
  jm[r].on = false;
  radio[r].setCCMode(0);
  applyCfg(r);
  idleRadio(r);
}

// Transmit a signed-us OOK timing list on radio r, repeated `reps` times, at max PA.
static uint32_t txRaw(uint8_t r, int reps, int32_t *list, uint16_t n) {
  if (scn[r].on) scanExit(r);                    // a radio cannot sweep and transmit at once
  if (jm[r].on) jamExit(r);                       // nor jam and transmit at once
  bool wasRx = cap[r].active;
  if (wasRx) detachInterrupt(digitalPinToInterrupt(GDO2[r]));   // free this radio for TX
  applyCfg(r);
  pinMode(GDO0[r], OUTPUT);
  digitalWrite(GDO0[r], LOW);
  radio[r].SetTx();
  uint32_t sent = 0;
  for (int rep = 0; rep < reps; rep++) {
    for (uint16_t i = 0; i < n; i++) {
      int32_t d = list[i];
      digitalWrite(GDO0[r], d > 0 ? HIGH : LOW);
      delayMicroseconds((uint32_t)(d > 0 ? d : -d));
      sent++;
    }
  }
  digitalWrite(GDO0[r], LOW);
  idleRadio(r);
  if (wasRx) rxArm(r);                           // restore capture if it was running
  return sent;
}

// ---- Command parsing ---------------------------------------------------------------------
static char line[8192];
static uint16_t lineLen = 0;
static int32_t txList[MAX_EDGES];

static long getKV(const char *s, const char *key, long defv) {
  const char *p = strstr(s, key);
  if (!p) return defv;
  return strtol(p + strlen(key), nullptr, 10);
}

static int8_t radioArg(const char *p) {
  while (*p == ' ') p++;
  if (*p == '0') return 0;
  if (*p == '1') return 1;
  return -1;
}

static void handle(char *s) {
  if (!strncmp(s, "PING", 4)) { Serial.printf("OK PONG CROW %s radios=2\n", FW_VERSION); return; }
  if (!strncmp(s, "INFO", 4)) {
    Serial.printf("OK INFO fw=%s board=evilcrow-rf-v2 spi=sck%u,miso%u,mosi%u "
                  "r0=cs%u,gdo0_%u,gdo2_%u r1=cs%u,gdo0_%u,gdo2_%u present=%d,%d\n",
                  FW_VERSION, PIN_SCK, PIN_MISO, PIN_MOSI,
                  CS[0], GDO0[0], GDO2[0], CS[1], GDO0[1], GDO2[1], rc[0].present, rc[1].present);
    return;
  }
  if (!strncmp(s, "CFG", 3)) {
    int8_t r = radioArg(s + 3);
    if (r < 0) { Serial.println("ERR cfg radio"); return; }
    long f = getKV(s, "f=", 0); if (f > 0) rc[r].mhz = f / 1000000.0f;
    if (strstr(s, "mod=ASK"))       rc[r].mod = 2;
    else if (strstr(s, "mod=2FSK")) rc[r].mod = 0;
    else if (strstr(s, "mod=GFSK")) rc[r].mod = 1;
    else if (strstr(s, "mod=MSK"))  rc[r].mod = 4;
    long dr = getKV(s, "drate=", -1); if (dr >= 0) rc[r].drate = dr / 1000.0f;
    long bw = getKV(s, "rxbw=", -1);  if (bw >= 0) rc[r].rxbw = bw;
    long dv = getKV(s, "dev=", -1);   if (dv >= 0) rc[r].dev = dv;
    if (strstr(s, "pa=max")) rc[r].pa = 12; else { long pa = getKV(s, "pa=", 99); if (pa != 99) rc[r].pa = pa; }
    // sq=<dB> squelches capture on carrier sense (-7..7 dB vs the AGC target); sq=off turns it off
    if (strstr(s, "sq=off")) rc[r].sq = SQ_OFF;
    else if (strstr(s, "sq=")) { long q = getKV(s, "sq=", 0); if (q < -7) q = -7; if (q > 7) q = 7; rc[r].sq = (int8_t)q; }
    if (scn[r].on) scanExit(r);
    if (jm[r].on) jamExit(r);
    // receiving: re-arm with the new settings (GDO0 and squelch included); otherwise apply them and stay idle
    if (cap[r].active) { detachInterrupt(digitalPinToInterrupt(GDO2[r])); rxArm(r); }
    else { applyCfg(r); idleRadio(r); }
    if (rc[r].sq == SQ_OFF) Serial.printf("OK CFG %d f=%.4f mod=%u pa=%d\n", r, rc[r].mhz, rc[r].mod, rc[r].pa);
    else Serial.printf("OK CFG %d f=%.4f mod=%u pa=%d sq=%d\n", r, rc[r].mhz, rc[r].mod, rc[r].pa, rc[r].sq);
    return;
  }
  if (!strncmp(s, "RXSTOP", 6)) {
    int8_t r = radioArg(s + 6); if (r < 0) { Serial.println("ERR rxstop radio"); return; }
    stopRx(r); Serial.printf("OK RXSTOP %d\n", r); return;
  }
  if (!strncmp(s, "RX", 2)) {
    int8_t r = radioArg(s + 2); if (r < 0) { Serial.println("ERR rx radio"); return; }
    startRx(r); Serial.printf("OK RX %d f=%.4f\n", r, rc[r].mhz); return;
  }
  if (!strncmp(s, "TXRAW", 5)) {
    int8_t r = radioArg(s + 5); if (r < 0) { Serial.println("ERR tx radio"); return; }
    long reps = getKV(s, "reps=", 1); if (reps < 1) reps = 1; if (reps > 50) reps = 50;
    const char *p = strstr(s, "reps="); p = p ? strchr(p, ' ') : nullptr;
    uint16_t n = 0;
    while (p && *p && n < MAX_EDGES) {
      while (*p == ' ') p++;
      if (!*p) break;
      char *end; long v = strtol(p, &end, 10);
      if (end == p) break;
      txList[n++] = (int32_t)v; p = end;
    }
    if (n == 0) { Serial.println("ERR tx empty"); return; }
    uint32_t sent = txRaw(r, (int)reps, txList, n);
    Serial.printf("OK TX %d sent=%lu reps=%ld edges=%u\n", r, (unsigned long)sent, reps, n);
    return;
  }
  if (!strncmp(s, "RSSI", 4)) {
    int8_t r = radioArg(s + 4); if (r < 0) { Serial.println("ERR rssi radio"); return; }
    Serial.printf("OK RSSI %d %d\n", r, radio[r].getRssi()); return;
  }
  if (!strncmp(s, "IDLE", 4)) {
    int8_t r = radioArg(s + 4); if (r < 0) { Serial.println("ERR idle radio"); return; }
    if (scn[r].on) scanExit(r);
    if (jm[r].on) jamExit(r);
    if (cap[r].active) stopRx(r); else idleRadio(r);
    Serial.printf("OK IDLE %d\n", r); return;
  }
  // JAMSTOP before JAM (shared prefix). JAM <r> mode=<name|id> f=<hz> [pa=max] -> continuous jam on radio r.
  if (!strncmp(s, "JAMSTOP", 7)) {
    int8_t r = radioArg(s + 7); if (r < 0) { Serial.println("ERR jamstop radio"); return; }
    if (jm[r].on) jamExit(r); else idleRadio(r);
    Serial.printf("OK JAMSTOP %d\n", r); return;
  }
  if (!strncmp(s, "JAM", 3)) {
    int8_t r = radioArg(s + 3); if (r < 0) { Serial.println("ERR jam radio"); return; }
    long f = getKV(s, "f=", 0); if (f > 0) rc[r].mhz = f / 1000000.0f;
    int mode = -1;
    for (int m = 0; m < J_COUNT; m++) {
      char key[24]; snprintf(key, sizeof(key), "mode=%s", JAM_NAMES[m]);
      if (strstr(s, key)) { mode = m; break; }
    }
    if (mode < 0) { long mi = getKV(s, "mode=", -1); if (mi >= 0 && mi < J_COUNT) mode = (int)mi; }
    if (mode < 0) { Serial.println("ERR jam mode"); return; }
    jamEnter(r, (uint8_t)mode);
    Serial.printf("OK JAM %d mode=%s f=%.4f\n", r, JAM_NAMES[mode], rc[r].mhz); return;
  }
  if (!strncmp(s, "DIAG", 4)) {
    for (uint8_t r = 0; r < 2; r++) {
      bool a = radio[r].getCC1101();
      bool b = radio[r].getCC1101();
      Serial.printf("DIAG %u getcc=%d,%d rssi=%d\n", r, a, b, radio[r].getRssi());
    }
    return;
  }
  if (!strncmp(s, "REINIT", 6)) {
    int8_t r = radioArg(s + 6); if (r < 0) { Serial.println("ERR reinit radio"); return; }
    if (cap[r].active) stopRx(r);
    scn[r].on = false; jm[r].on = false;
    radio[r].Init();
    rc[r].present = radio[r].getCC1101();
    applyCfg(r);
    idleRadio(r);
    Serial.printf("OK REINIT %d present=%d\n", r, rc[r].present);
    return;
  }
  // Bench diagnostics: raw CC1101 register access. WREG <r> <addr> <val> / RREG <r> <addr> (hex, no 0x).
  if (!strncmp(s, "WREG", 4) || !strncmp(s, "RREG", 4)) {
    int8_t r = radioArg(s + 4); if (r < 0) { Serial.println("ERR reg radio"); return; }
    char *p = (char *)s + 4; while (*p == ' ') p++; p++;      // past the radio digit
    char *e; long a = strtol(p, &e, 16);
    if (e == p || a < 0 || a > 0x3D) { Serial.println("ERR reg addr"); return; }
    if (s[0] == 'W') {
      // Config registers only: 0x30-0x3D are command strobes (0x35 = STX would transmit), never written here.
      if (a > 0x2E) { Serial.println("ERR reg addr"); return; }
      long v = strtol(e, &p, 16); if (p == e || v < 0 || v > 0xFF) { Serial.println("ERR reg val"); return; }
      radio[r].SpiWriteReg((uint8_t)a, (uint8_t)v);
    }
    uint8_t v = a >= 0x30 ? radio[r].SpiReadStatus((uint8_t)a) : radio[r].SpiReadReg((uint8_t)a);
    Serial.printf("OK REG %d %02lX=%02X\n", r, a, v);
    return;
  }
  // Bench diagnostic: retune radio r the way doSweep does, then sample MARCSTATE and RSSI at fixed times after SRX.
  if (!strncmp(s, "PROBE", 5)) {
    int8_t r = radioArg(s + 5); if (r < 0) { Serial.println("ERR probe radio"); return; }
    long f = getKV(s, "f=", 433920000L);
    if (cap[r].active) stopRx(r);
    if (scn[r].on) scanExit(r);
    if (!strstr(s, "keep")) applyCfg(r);          // "keep": leave any WREG tweaks in place
    static const uint16_t at[] = { 0, 50, 100, 200, 300, 500, 800, 1000, 1500, 2000, 3000, 5000, 10000, 20000 };
    const int N = sizeof(at) / sizeof(at[0]);
    uint8_t ms[N]; int rs[N];
    bool nocal = strstr(s, "nocal") != nullptr;   // skip setMHZ (no retune): only SIDLE -> SRX
    radio[r].setSidle();
    if (!nocal) radio[r].setMHZ(f / 1000000.0f);
    radio[r].SetRx();
    uint32_t t0 = micros();
    for (int i = 0; i < N; i++) {
      while (micros() - t0 < at[i]) { }
      ms[i] = radio[r].SpiReadStatus(0x35) & 0x1F;
      rs[i] = radio[r].getRssi();
    }
    idleRadio(r);
    Serial.printf("PROBE %d f=%ld", r, f);
    for (int i = 0; i < N; i++) Serial.printf(" t%u:m%02X:%d", at[i], ms[i], rs[i]);
    Serial.print('\n');
    return;
  }
  // SCANSTOP must be tested before SCAN (shared prefix).
  if (!strncmp(s, "SCANSTOP", 8)) {
    int8_t r = radioArg(s + 8); if (r < 0) { Serial.println("ERR scanstop radio"); return; }
    if (scn[r].on) scanExit(r); else idleRadio(r);
    Serial.printf("OK SCANSTOP %d\n", r); return;
  }
  if (!strncmp(s, "SCAN", 4)) {
    int8_t r = radioArg(s + 4); if (r < 0) { Serial.println("ERR scan radio"); return; }
    long start = getKV(s, "start=", 433000000L);
    long step  = getKV(s, "step=", 100000L);
    long n     = getKV(s, "n=", 64); if (n < 2) n = 2; if (n > SCAN_MAX) n = SCAN_MAX;
    // Per-channel RSSI settle in us. Bench: 400 left quiet channels ~5 dB high, 700 reads the true floor.
    long settle = getKV(s, "settle=", 700); if (settle < 100) settle = 100; if (settle > 5000) settle = 5000;
    if (jm[r].on) jamExit(r);
    if (cap[r].active) stopRx(r);
    scn[r] = { false, start, step, (int)n, (uint16_t)settle };
    applyCfg(r);
    scanEnter(r);                                 // sweep gain/modem settings + per-channel calibration (~1 ms/ch)
    scn[r].on = true;
    Serial.printf("OK SCAN %d start=%ld step=%ld n=%ld\n", r, start, step, n);
    return;
  }
  Serial.println("ERR unknown");
}

// One RSSI sweep across the scan range on radio r: retune each channel, let RX settle, read the signal strength.
// Streamed as "SCAN <r> <dbm0> <dbm1> ..." for the host to draw as one waterfall row.
static void doSweep(uint8_t r) {
  const Scan sc = scn[r];
  Serial.printf("SCAN %u", r);
  for (int i = 0; i < sc.n; i++) {
    // Hop with the stored calibration (no ~800 us recal), enter RX, then give the RSSI time to settle. Bench timing
    // with the sweep settings from scanEnter(): RX ~100 us after SRX; a strong signal reads right ~300 us later, but
    // the noise floor keeps falling until ~700 us (the default settle), so quiet channels read true, not a flat floor.
    radio[r].SpiStrobe(S_SIDLE);
    waitMarc(r, MARC_IDLE, 500);
    const uint8_t *c = scanCal[r][i];
    radio[r].SpiWriteReg(R_FREQ2, c[0]);   radio[r].SpiWriteReg(R_FREQ1, c[1]); radio[r].SpiWriteReg(R_FREQ0, c[2]);
    radio[r].SpiWriteReg(R_FSCTRL0, c[3]); radio[r].SpiWriteReg(R_TEST0, c[4]);
    radio[r].SpiWriteReg(R_FSCAL3, c[5]);  radio[r].SpiWriteReg(R_FSCAL2, c[6]); radio[r].SpiWriteReg(R_FSCAL1, c[7]);
    radio[r].SpiStrobe(S_SRX);
    waitMarc(r, MARC_RX, 1000);
    delayMicroseconds(sc.settleUs);
    Serial.printf(" %d", radio[r].getRssi());
  }
  Serial.print('\n');
  radio[r].SpiStrobe(S_SIDLE);
}

static void flushBursts() {
  for (uint8_t r = 0; r < 2; r++) {
    if (!cap[r].active || cap[r].count == 0) continue;
    // Signed: an edge interrupt between reading micros() and reading lastEdgeUs makes lastEdgeUs the later of the two,
    // and the unsigned difference then wrapped to ~4e9, which read as a long gap and flushed the burst mid-frame (frames
    // came out as two pieces, the interval at the split lost, so neither piece decoded).
    int32_t idle = (int32_t)(micros() - cap[r].lastEdgeUs);
    if (idle < (int32_t)GAP_US) continue;
    noInterrupts();
    uint16_t n = cap[r].count;
    static int32_t snap[MAX_EDGES];
    for (uint16_t i = 0; i < n; i++) snap[i] = cap[r].buf[i];
    cap[r].count = 0; cap[r].have = false;
    interrupts();
    if (n < MIN_EDGES) continue;                 // drop noise
    Serial.printf("RX %u %u", r, n);
    for (uint16_t i = 0; i < n; i++) Serial.printf(" %ld", (long)snap[i]);
    Serial.print('\n');
  }
}

void setup() {
  Serial.begin(115200);
  delay(200);
  for (uint8_t r = 0; r < 2; r++) {
    radio[r].setSpiPin(PIN_SCK, PIN_MISO, PIN_MOSI, CS[r]);
    radio[r].setGDO(GDO0[r], GDO2[r]);
    // Zero the driver's built-in per-band FSCTRL0 offsets (clb1..4): they are tuned to the driver author's modules and
    // on this board put every carrier about 52.5 kHz high (TX, RX tuning and SCAN labels alike). With these at 0 the
    // carrier lands within crystal tolerance of the asked frequency (bench: 433.920 reads 433.9176, about -5.5 ppm).
    for (uint8_t b = 1; b <= 4; b++) radio[r].setClb(b, 0, 0);
    radio[r].Init();
    rc[r].present = radio[r].getCC1101();
    applyCfg(r);
    idleRadio(r);
  }
  // The very first detection runs before the shared SPI bus has fully settled, so radio 0 can
  // read as absent on its own Init. Re-check once both radios are up; this reads both reliably.
  for (uint8_t r = 0; r < 2; r++) rc[r].present = radio[r].getCC1101();
  Serial.printf("OK BOOT CROW %s radios=2 present=%d,%d\n", FW_VERSION, rc[0].present, rc[1].present);
}

void loop() {
  while (Serial.available()) {
    char c = (char)Serial.read();
    if (c == '\r') continue;
    if (c == '\n') { line[lineLen] = 0; if (lineLen) handle(line); lineLen = 0; }
    else if (lineLen < sizeof(line) - 1) line[lineLen++] = c;
  }
  flushBursts();
  for (uint8_t r = 0; r < 2; r++) if (scn[r].on) doSweep(r);
  for (uint8_t r = 0; r < 2; r++) if (jm[r].on) radio[r].SendData(jamBuf[r], 60);   // both radios jam at once if set
}
