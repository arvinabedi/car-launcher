# Android Auto in Dash

The code in this `auto/` package connects Dash to the head unit server that Android Auto
runs on the phone (Wi-Fi, TCP port 5277) and shows the projected screen. It is a fresh,
lean implementation, but every message, field number and rule here was learned from

**Open Headunit (Headunit Revived) 4.2.2**, by André Rinas and contributors,
https://github.com/andreknieriem/open-headunit — licensed **AGPL-3.0**.

The TLS client certificate and private key in `res/raw/aa_cert` and `res/raw/aa_key` are
the Google Automotive Link head-unit identity carried unchanged from that project.

Because this package is a derivative work of an AGPL-3.0 program, **Dash as a whole is
distributed under AGPL-3.0** (see `/LICENSE`). The source is public at
https://github.com/arvinabedi/car-launcher.
