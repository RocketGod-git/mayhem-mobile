# rtl_tcp WebSocket bridge

This program lets the Mayhem Mobile web app use an RTL-SDR that is plugged into another computer. That computer shares the dongle with `rtl_tcp`. A browser cannot open a plain TCP connection, so the bridge accepts a secure WebSocket from the browser and relays the bytes to `rtl_tcp` and back, unchanged.

```
browser  --wss://-->  rtl_tcp_bridge.py  --tcp-->  rtl_tcp  --usb-->  RTL-SDR
```

The bridge is one Python file. It needs Python 3.8 or later and nothing else, so it runs as is on a Raspberry Pi.

## What it allows

- It connects to one `rtl_tcp` server, set with `--upstream`. The browser cannot choose another address.
- It listens on 127.0.0.1 unless you give another address with `--listen`. It refuses to listen on any other address without TLS.
- It accepts only pages from the origins you list with `--allow-origin`. A request with another `Origin` header, or with none, gets `403 Forbidden`.
- With `--token-file`, a client must also send a shared token.
- It serves one client at a time, because `rtl_tcp` serves one client at a time. A second client gets the close reason "another client is using the radio". When the client leaves, the bridge closes its connection to `rtl_tcp`.
- It logs one line per connection: the client address, the origin, the result, the bytes each way and the duration. It does not log samples or the token.

## Step 1: run rtl_tcp on the same computer

Bind `rtl_tcp` to localhost so that only the bridge can reach it:

```sh
rtl_tcp -a 127.0.0.1 -p 1234
```

For an RTL-SDR Blog V4, use the `rtl_tcp` from the RTL-SDR Blog drivers.

## Step 2: get a certificate the browser trusts

The web app is served over https, so the browser only allows a `wss://` connection, and only to a server whose certificate it trusts. The browser does not show a certificate warning for a WebSocket. An untrusted certificate shows up in the app only as "Could not reach the bridge". Pick one of these two ways.

### Option A: a reverse proxy with a real certificate (recommended)

Use this when the computer has a DNS name, such as `sdr.example.net`. [Caddy](https://caddyserver.com/) gets and renews a certificate from Let's Encrypt by itself and passes WebSockets through. The bridge stays on 127.0.0.1 without TLS, and Caddy handles TLS.

`/etc/caddy/Caddyfile`:

```
sdr.example.net {
    reverse_proxy 127.0.0.1:8765
}
```

Run the bridge with its defaults:

```sh
python3 rtl_tcp_bridge.py --allow-origin https://example.github.io
```

The address for the app is `wss://sdr.example.net/`.

Tradeoffs:

- Every browser trusts the certificate. Nothing needs installing on the computers that open the app.
- Let's Encrypt must check that you control the name. The usual check needs ports 80 and 443 open to the internet. For a computer that is only on a private network, use Caddy's DNS challenge with a plugin for your DNS provider.
- The log shows 127.0.0.1 as the client address, because every connection comes through Caddy.

### Option B: the bridge's own TLS with a private certificate authority

Use this on a private network without a public DNS name. You make a certificate authority (CA), sign a certificate for the bridge with it, and add the CA to the trust store of each computer that opens the app.

Make the CA once, and keep `ca.key` somewhere safe:

```sh
openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -subj "/CN=rtl_tcp bridge CA" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -keyout ca.key -out ca.pem
```

Make the bridge's certificate. List every name and address the browser will use in `subjectAltName`:

```sh
openssl req -newkey rsa:2048 -nodes -subj "/CN=sdr.example.net" -keyout key.pem -out bridge.csr
printf "subjectAltName=DNS:sdr.example.net,IP:192.0.2.10\nextendedKeyUsage=serverAuth\n" > bridge.ext
openssl x509 -req -in bridge.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 825 -extfile bridge.ext -out cert.pem
```

Run the bridge with TLS on all addresses:

```sh
python3 rtl_tcp_bridge.py --listen 0.0.0.0:8443 --cert cert.pem --key key.pem \
  --allow-origin https://example.github.io
```

The address for the app is `wss://sdr.example.net:8443/` or `wss://192.0.2.10:8443/`.

Add `ca.pem` to the trust store of each computer that opens the app:

- Windows: open `ca.pem` and choose Install Certificate, Local Machine, "Trusted Root Certification Authorities".
- macOS: add it to the System keychain in Keychain Access and set it to Always Trust.
- Linux: Chrome and Edge read their own store. Run `certutil -d sql:$HOME/.pki/nssdb -A -t "C,," -n "rtl_tcp bridge CA" -i ca.pem` (from the `libnss3-tools` package), then restart the browser.
- Android: Settings, Security, Encryption and credentials, Install a certificate, CA certificate.

Tradeoffs:

- It works with no DNS name and no internet access.
- Each computer and phone needs the CA installed, and anyone who has `ca.key` can make certificates those devices trust. Keep it offline, or delete it after you make the bridge's certificate.
- A self-signed certificate without a CA is not enough. The browser refuses it and gives no prompt to accept it for a WebSocket.

## Step 3: set the allowed origin

`--allow-origin` is the address of the web app up to the host and port, with no path. If the app is at `https://example.github.io/mayhem/`, the origin is `https://example.github.io`. To check, open the browser console on the app's page and type `location.origin`. Give `--allow-origin` once for each site that may connect.

## Step 4: add a token (optional)

The origin check stops other web pages from using your radio. It does not stop a program that sends a false `Origin` header. If the bridge is reachable from a network you do not control, also require a token:

```sh
openssl rand -hex 24 > token.txt
python3 rtl_tcp_bridge.py ... --token-file token.txt
```

Put the token in the address you enter in the app: `wss://sdr.example.net/?token=<the token>`. The browser keeps this address in its local storage. Other clients may send the token as the first text message instead.

## Step 5: connect from the app

1. Open RADIO (Settings, RADIO, or tap the gain pill on any app's card).
2. Under NETWORK, enter the bridge address, such as `wss://sdr.example.net/`.
3. Tap CONNECT.

Chrome, Edge and Opera ask once whether this site may reach devices on your local network, when the bridge has a private address such as `192.0.2.10` or `localhost`. Choose Allow. If you blocked it, turn it back on in the browser's site settings for the app's address.

The app remembers the address. While connected, a radio plugged into USB is left alone. DISCONNECT, or CONNECT on a USB radio, ends the network connection.

At 2.4 Msps the stream is about 40 Mbit/s, so use a wired link or strong Wi-Fi.

## Run it as a service

`rtl-tcp-bridge.service` is an example systemd unit. Change the paths and the origin, then follow the steps at the top of the file. `rtl_tcp` needs its own service or another way to start.

## Messages in the app

| Message | What to check |
| --- | --- |
| Could not reach the bridge. Check the URL and that its certificate is trusted. | The address and port, that the bridge is running, the certificate (Step 2), and the origin (Step 3). The browser reports all of these the same way. The bridge log shows "origin refused" when the origin is wrong. |
| Could not reach the bridge. ... The browser is blocking this page from your local network. | The browser's site settings for the app's address: allow local network access (Step 5). |
| The bridge closed the link: token refused. | The token in the address. |
| The bridge closed the link: another client is using the radio. | Another browser or program has the radio. |
| The bridge closed the link: the rtl_tcp server is not reachable. | That `rtl_tcp` runs on the address given to `--upstream`. |
| The bridge answered, but no rtl_tcp server did. | That `rtl_tcp` is running and the dongle is plugged in. |
| Lost the link to the bridge. | The network between the browser and the bridge. |

## Options

| Option | Default | Meaning |
| --- | --- | --- |
| `--listen HOST:PORT` | `127.0.0.1:8765` | Where to accept WebSockets. Any address other than loopback needs `--cert` and `--key`. |
| `--upstream HOST:PORT` | `127.0.0.1:1234` | The `rtl_tcp` server. |
| `--cert FILE`, `--key FILE` | none | TLS certificate chain and private key, in PEM. |
| `--allow-origin ORIGIN` | required | An origin that may connect. Repeat for more than one. |
| `--token-file FILE` | none | A file holding the shared token. |
| `--max-frame BYTES` | `4096` | The largest message the bridge accepts from a client. `rtl_tcp` commands are 5 bytes. |

## Tests

From the repository root:

```sh
python3 -m unittest discover -s tools/rtl-tcp-bridge -v
```

The tests start a fake `rtl_tcp` server on 127.0.0.1 and do not touch any radio.
