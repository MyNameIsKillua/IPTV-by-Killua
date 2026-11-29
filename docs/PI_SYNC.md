# Sync through the owner's own server

Status: built 29 November 2026 and, at the owner's decision on 30 November, part of the public
build — **hidden**: the Sync section appears only after seven quick taps on the version number in
Settings (`TapUnlock`), or once a device is already connected. No real server has been used yet:
everything was checked against fakes and a local MockWebServer only.

## What it is

Every device — the Windows client, the phone, the television — writes its own file into one folder
on a WebDAV server **the owner runs**, and reads everyone else's. There is no server operated by
this project and no address in the code: the address, the username and the password are typed into
each device and kept there, sealed (DPAPI on Windows, the Android keystore on Android).

```
https://<your server>/killua-iptv/<account fingerprint>/<device id>.json
```

Each file is an ordinary export with two optional additions — a random device id and a list of
removals — so any of them can still be opened or imported by hand. What travels is what the export
carries: watch progress, film and series favourites, the saved list, recent channels. Credentials
never do.

The merge rule, why removals are worked out rather than recorded, and the guard that keeps a wiped
device from emptying the others are in `SyncReconciler` in `:shared`.

## When it runs

| Client | When |
| --- | --- |
| Windows | Once the account's data is loaded; 10 s after a change, at most once a minute; every 5 minutes; for up to 4 s when the window closes or the account signs out |
| Android | When the app comes to the front; every 5 minutes while in front; when it goes to the background |

A sync reads the other files, applies the changes locally, and only then writes this device's own
file. A failed local write therefore never looks, next time, like something removed.

## Setting up the Raspberry Pi

Assumes Raspberry Pi OS (or any Debian) with Tailscale already installed and signed in. Nothing here
is reachable from the internet: `tailscale serve` exposes the share to your own tailnet only. Do
**not** use `tailscale funnel`, which would publish it.

1. In the Tailscale admin console, under **DNS**, make sure **MagicDNS** is on and enable
   **HTTPS Certificates**. This is what gives the Pi a real certificate, and the clients refuse
   plain `http://`.
2. On the Pi:

   ```bash
   sudo apt update
   sudo apt install -y rclone apache2-utils
   sudo useradd --system --create-home --home-dir /var/lib/killua-sync killua-sync
   sudo mkdir -p /var/lib/killua-sync/data /etc/killua-sync
   sudo chown killua-sync: /var/lib/killua-sync/data
   # Prompts for the password. Make it long and keep it in your password manager.
   sudo htpasswd -cB /etc/killua-sync/htpasswd killua
   sudo chown root:killua-sync /etc/killua-sync/htpasswd
   sudo chmod 640 /etc/killua-sync/htpasswd
   ```

3. Create `/etc/systemd/system/killua-sync.service`:

   ```ini
   [Unit]
   Description=Killua IPTV sync (WebDAV, tailnet only)
   After=network-online.target
   Wants=network-online.target

   [Service]
   User=killua-sync
   ExecStart=/usr/bin/rclone serve webdav /var/lib/killua-sync/data --addr 127.0.0.1:8080 --htpasswd /etc/killua-sync/htpasswd
   Restart=on-failure
   NoNewPrivileges=true
   ProtectSystem=strict
   ProtectHome=true
   ReadWritePaths=/var/lib/killua-sync/data

   [Install]
   WantedBy=multi-user.target
   ```

   ```bash
   sudo systemctl daemon-reload
   sudo systemctl enable --now killua-sync
   sudo tailscale serve --bg 8080
   tailscale serve status
   ```

   `rclone` listens on `127.0.0.1` only; `tailscale serve` puts HTTPS in front of it at
   `https://<pi name>.<tailnet>.ts.net/`. That is the address every device gets.

## Connecting the devices

**Before the first connect, export each device's data** (Settings → Export) as a backup. The first
sync merges everything and removes nothing, but this is new code against a real server for the
first time, and a file per device costs nothing.

- **Windows**: Settings → tap **Version** seven times quickly → **Sync** appears under *Your data* →
  address, `killua`, the password → **Connect**.
- **Android / television**: the Tailscale app must be connected. Settings → tap **Version** seven
  times → **Sync** → the same three → **Connect**.

**The first sync merges, it does not pick a winner.** No device has a previous upload yet, so
nothing counts as removed: My list, favourites, recent channels and every position from every
device are combined, and where the same title has a position on two devices the newer one wins.
Connect the devices one after another, then press **Sync now** once more on each — or wait five
minutes — and all of them hold the same lists.

Connect lists the account's folder — creating it on the first device — and keeps the login only if
that worked.

## What is stored where

| Where | What | Credentials? |
| --- | --- | --- |
| Pi, `/var/lib/killua-sync/data` | One export per device per account | No — the account is a one-way fingerprint |
| Windows, `%LOCALAPPDATA%\KilluaIPTV\sync-login.bin` | The sync login, DPAPI-sealed | Yes, sealed; deleted on *Turn off sync* or a refused login |
| Windows, `%LOCALAPPDATA%\KilluaIPTV\sync-state.json` | Device id, last upload per account | No |
| Android, no-backup preferences | The sync login, keystore-encrypted, own key alias | Yes, encrypted; same deletion rules |
| Android, `noBackupFilesDir/sync-state.json` | Device id, last upload for the signed-in account | No |

## Limits worth knowing

- A removal is dated to the sync that noticed it, not the tap; a removal and a re-add on two devices
  between the same two syncs can therefore resolve either way.
- Removing the very last thing someone has does not travel (the wiped-device guard).
- Removals are remembered for a year; a device away longer may hand a row back.
- Devices compare wall-clock times. A device whose clock is badly wrong will win or lose ties it
  should not.

## Manual verification, none of it done yet

1. Pi set up as above; `curl -u killua https://<pi>.<tailnet>.ts.net/` from a tailnet machine
   answers rather than refusing the certificate.
2. Windows: connect. The status reads *Synced … no other device yet*. On the Pi, a folder
   `killua-iptv/<64 hex>/` holds one `.json` file; open it and confirm no server address, username or
   password of the IPTV account is in it.
3. Phone: connect. Status *with 1 other device*. A film watched halfway on Windows offers to resume
   at the same place on the phone after the phone comes to the front.
4. Heart a film on the phone, leave the app; within a minute of the next Windows sync it is hearted
   there. Un-heart it on Windows, close the window; open the phone: gone.
5. Turn the Pi off. Both clients say *could not be reached*, keep working, and catch up when it is
   back.
6. Change the password on the Pi. The next sync says the login was not accepted and the Sync section
   asks for it again.
7. Sign out on the phone and back in: nothing disappears on Windows, and the phone fills back up.
