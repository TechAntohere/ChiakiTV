<p align="center">
<img width="1920" height="384" alt="Chiaki TV" src="docs/readme/banner.png" />
</p>

# Chiaki TV

Play your PlayStation games on an Android TV, TV stick, tablet or phone.

Stream via Remote Play or Cloud: current-gen games and the PS Now (PS Plus Premium) catalog, in a console-style
interface. A DualSense-first experience.

**PS5 cloud streaming isn't available right now.** Remote Play on PS5 and PS4 and the PS Now catalog work as normal.

**Over Bluetooth, connect the controller only when the app is open**, and reconnect it when you reopen the app.

<p align="center">
  <a href="https://github.com/TechAntohere/ChiakiTV/releases"><img src="https://img.shields.io/github/v/release/TechAntohere/ChiakiTV?include_prereleases&label=Latest%20download&style=for-the-badge&color=1F8A5B" alt="Latest download"></a>
  <a href="https://revolut.me/antoniogabriel0702"><img src="https://img.shields.io/badge/Support-Revolut-0B1F3A?style=for-the-badge&logo=revolut&logoColor=white" alt="Support via Revolut"></a>
</p>

## Contributors

All of the features here have been researched within the Chiaki team.

<table>
  <tr>
    <th>Fork maintainer</th>
    <th colspan="4">Special thanks to</th>
  </tr>
  <tr>
    <td align="center"><a href="https://github.com/TechAntohere"><img src="https://github.com/TechAntohere.png?size=160" width="80" height="80" alt="TechAntohere"><br>TechAntohere</a></td>
    <td align="center"><a href="https://github.com/streetpea"><img src="https://github.com/streetpea.png?size=160" width="80" height="80" alt="streetpea"><br>streetpea</a></td>
    <td align="center"><a href="https://github.com/kyogre404"><img src="https://github.com/kyogre404.png?size=160" width="80" height="80" alt="kyogre404"><br>kyogre404</a></td>
    <td align="center"><a href="https://github.com/grill2010"><img src="https://github.com/grill2010.png?size=160" width="80" height="80" alt="grill2010"><br>grill2010</a></td>
    <td align="center"><a href="https://github.com/forward-technologies"><img src="https://github.com/forward-technologies.png?size=160" width="80" height="80" alt="forward-technologies"><br>forward-technologies</a></td>
  </tr>
</table>

## Main features

### Streaming

| | Remote Play PS5 | Remote Play PS4 | Cloud PS5 games | PS Now catalog (PS4 / PS3) |
|---|---|---|---|---|
| Resolution | 360p to 1080p | 360p to 1080p | 720p to 4K | 720p, 1080p |
| Frame rate | 30 or 60 fps | 30 or 60 fps | 60 fps | 60 fps |
| Codec | H.264, HEVC | H.264 | H.264, HEVC | H.264 |
| HDR | ✓ | ✗ | ✓ | ✗ |
| 3D Audio for headphones | ✓ | ✗ | ✗ | ✗ |
| Bitrate | Auto, 5 to 250 Mbps | Auto, 5 to 50 Mbps | 2 to 200 Mbps | 2 to 200 Mbps |
| Datacenter picked by ping | ✗ | ✗ | ✓ | ✓ |
| Cloud console accessibility | ✗ | ✗ | ✓ | ✗ |

Remote Play on PS5 goes up to 100 Mbps on TVs, and up to 120 Mbps at 30 fps.

Cloud goes up to 50 Mbps on TVs.

Amlogic chips on Android TV platforms default to H.264 decoding.

In PS Cloud, 1440p and 4K always stream as HEVC.

In Remote Play PS5, 3D Audio can be switched on and off from the stream menu while you play.

**Cloud game library:** see which games you own and which come from PS Plus, and filter by platform and genre.

### DualSense-first experience

Everything below works over Bluetooth, no dongle, and over a USB cable. Android asks for access when you plug the
controller in: allow it. The controller on the cable is player 1.

| | Remote Play PS5 | Remote Play PS4 | Cloud PS5 games | PS Now catalog (PS4 / PS3) |
|---|---|---|---|---|
| **Feedback** | | | | |
| HD haptics | ✓ | ✗ | ✓ | ✗ |
| Adaptive triggers | ✓ | ✗ | ✓ | ✗ |
| Rumble | ✓ | ✓ | ✓ | ✓ |
| **Audio** | | | | |
| Controller speaker | ✗ | ✗ | ✓ | ✗ |
| Headphone jack | ✓ | ✓ | ✓ | ✓ |
| Microphone (USB) | ✓ | ✓ | ✗ | ✗ |
| **Lights** | | | | |
| Lightbar game colours | ✓ | ✓ | ✓ | ✓ |
| Player lights | ✓ | ✓ | ✓ | ✓ |
| **Input** | | | | |
| Touchpad | ✓ | ✓ | ✓ | ✓ |
| Gyro | ✓ | ✓ | ✓ | ✓ |

**Automatic output switching:** hear your game through your wired headphones by plugging them into your
DualSense's headphone jack. Unplugging them turns the controller speaker back on. Works in PS Cloud games that
support it.

**Per-controller volume:** set the speaker and headphone volume of each DualSense from the side menu while you play.

**Notifications:** when a controller connects or disconnects, runs low on battery, or has headphones plugged in or
out.

**PS button in Remote Play:** choose who gets the PS button in Settings › Controls › PS button while streaming.
Menu mode keeps it for Chiaki TV's stream menu. Console mode sends it to your PS5 or PS4, like on the real console.

| | Menu mode (default) | Console mode |
|---|---|---|
| Press | Opens the stream menu | PS press on the console |
| Hold | Opens the stream menu | PS hold on the console |
| Double-press | ✗ | Opens the stream menu |

In Menu mode, the console's control center is one button away in the stream menu. In PS Cloud games the PS
button always opens the stream menu.

### Screenshots

<p align="center">
  <img src="docs/readme/01-home.jpg" alt="Home: your consoles, controller, trophies and recently played games" width="49%">
  <img src="docs/readme/02-side-menu.jpg" alt="Side menu: profile, controllers and settings" width="49%">
</p>
<p align="center">
  <img src="docs/readme/03-remote-play.jpg" alt="Remote Play: your consoles and the games installed on them" width="49%">
  <img src="docs/readme/04-cloud.jpg" alt="Cloud: your games, ready to stream" width="49%">
</p>
<p align="center">
  <img src="docs/readme/05-search.jpg" alt="Search with the controller keyboard" width="49%">
  <img src="docs/readme/06-cloud-library.jpg" alt="Cloud library: owned and PS Plus games, platform and genre filters" width="49%">
</p>
<p align="center">
  <img src="docs/readme/07-version-choice.jpg" alt="Games sold as PS4 and PS5 editions: pick which version to play" width="49%">
  <img src="docs/readme/08-remote-or-stream.jpg" alt="A game on your console and in the cloud: pick Remote Play or Stream" width="49%">
</p>
<p align="center">
  <img src="docs/readme/09-trophies.jpg" alt="Trophies for every game, with rarity and when you earned them" width="49%">
  <img src="docs/readme/10-triggers.jpg" alt="Try the triggers: feel every adaptive trigger effect" width="49%">
</p>
<p align="center">
  <img src="docs/readme/12-remote-play-menu.jpg" alt="Stream menu in Remote Play: close stream, controllers, picture quality, 3D Audio" width="49%">
  <img src="docs/readme/11-stream-menu.jpg" alt="Stream menu in a cloud game: close stream, trophies, saved data, controllers" width="49%">
</p>

### Now on Phones

<p align="center">
  <img src="docs/readme/phone-01-home.jpg" alt="Phone Home: your last game, widgets and recently played" width="19%">
  <img src="docs/readme/phone-02-remote-play.jpg" alt="Phone Remote Play: your console and its games" width="19%">
  <img src="docs/readme/phone-03-cloud.jpg" alt="Phone Cloud tab: a game ready to stream" width="19%">
  <img src="docs/readme/phone-04-cloud-library.jpg" alt="Phone Cloud library: search, filters and genres" width="19%">
  <img src="docs/readme/phone-05-side-menu.jpg" alt="Phone side menu: controllers and settings" width="19%">
</p>
<p align="center">
  <img src="docs/readme/phone-06-home-sideways.jpg" alt="Phone sideways: Home with its widgets" width="49%">
  <img src="docs/readme/phone-07-home-game.jpg" alt="Phone sideways: Home with a game picked" width="49%">
</p>
<p align="center">
  <img src="docs/readme/phone-08-remote-play-sideways.jpg" alt="Phone sideways: Remote Play" width="49%">
  <img src="docs/readme/phone-09-cloud-sideways.jpg" alt="Phone sideways: the Cloud tab" width="49%">
</p>
<p align="center">
  <img src="docs/readme/phone-10-cloud-library-sideways.jpg" alt="Phone sideways: the Cloud library" width="32%">
  <img src="docs/readme/phone-11-remote-play-menu.jpg" alt="Stream menu in Remote Play on a phone" width="32%">
  <img src="docs/readme/phone-12-stream-menu.jpg" alt="Stream menu in a cloud game on a phone" width="32%">
</p>

### Other features

**Phones:** a layout made for phones, upright and sideways, with an on-screen controller. The phone's gyro stands in for
the controller's while none is connected, and you can sign in through PS App.

**Home screen music:** a game's menu theme plays while it's selected on Home, for PS5 and PS4 games. Turn it on or
off and set its volume in Settings › Home.

**Trophies:** in PS Cloud games, see the game's trophies in the stream menu and get a pop-up when you unlock one.

**Friends:** see which PSN friends are online and compare trophies with them.

**Lightbar on Home:** keep your DualSense lit outside a stream, in any colour you like.

**Multi-profile support**, with easy sign-in via QR code.

### Local multiplayer

Connect another controller and it joins as the next player, with its own feedback and lights.

| | How extra players join | What you need |
|---|---|---|
| Remote Play PS5 | With their own PSN account, chosen for each controller in the side menu ("Who's playing?") | Their PSN account added in the app and signed in as a user on the PS5 |
| Remote Play PS4 | They join the stream and the PS4 assigns the account itself, inside the stream | Nothing extra |
| PS Cloud | As a guest for now. **A PSN account per controller is coming soon** | Nothing extra |

Up to 4 controllers are supported. **On Android TV we currently recommend up to 2**: every DualSense streams its
audio and haptics over Bluetooth, and TV sticks share one radio between Bluetooth and Wi-Fi. **For more than 2
controllers, use a wired LAN connection** for the TV.

### Optimizations

**Hardware video decoding** on every device (H.264 and HEVC through Android's MediaCodec), with each chip's own
low-latency options:

| Chip family | Found in | What Chiaki TV does |
|---|---|---|
| Amlogic | Xiaomi Mi TV Stick and Mi Box, many TV boxes | Amlogic low-latency mode. Frames are shown as soon as they're decoded at 1080p; at 1440p and 4K a shallow pacer keeps the decoder from running out of buffers |
| Qualcomm Snapdragon | Phones and tablets | Android low-latency mode plus Qualcomm's decode-order output and low-latency path |
| HiSilicon | Huawei and Honor TV boxes | HiSilicon low-latency video mode |
| Samsung Exynos | Phones and tablets | Exynos low-latency decoding |
| Others (Nvidia Tegra, MediaTek, Realtek, Broadcom) | Shield TV, Sony, TCL, Philips and Hisense TVs | Android's standard low-latency mode |

If a decoder refuses the low-latency options, Chiaki TV falls back to normal decoding instead of failing.

**Display:** frame pacing synced to the screen, and the TV switched to an exact 60 Hz mode for the stream.

**Frame generation (experimental):** on phones and tablets with a supported Snapdragon chip, Qualcomm's frame
extrapolation predicts frames between the game's, so 60 fps can show as 120 on a 120 Hz screen. It doesn't work on TVs
or with HDR.

| Supported graphics chips | Found in |
|---|---|
| Adreno 644, 660, 720 to 750 and 810 to 850 | Mostly Snapdragon 888 and newer |

To try it:
1. In Settings › About, tap Version 7 times. This shows the Debug settings.
2. In Settings › Debug, turn on Frame generation. The app tells you if your chip can do it.
3. While you stream, turn it on in the stream menu under Picture quality.

**Audio:** low-latency audio output (Oboe).

**Lost-packet recovery:** game audio, controller speaker and haptics frames lost on Wi-Fi are rebuilt from the
spare copies the console sends, so there's no gap.

**Lighter UI on TV sticks:** background effects scale down on weaker devices.

### Tested with

| Device | Platform |
|---|---|
| Xiaomi 4K TV Stick Gen 2 | Amlogic |
| Android tablet | Snapdragon |
| Android phone | Snapdragon |
| Two DualSense controllers | Bluetooth |
| One DualSense controller | USB |

Other Android TV devices, phones and tablets should work. If yours doesn't, [open a bug report](../../issues/new/choose).

## Contributions

**Bug reports and feature ideas are always welcome**: [open an issue](../../issues/new/choose).

Code contributions are allowed, **even if AI-assisted**, under these conditions:

| Rule | What we need |
|---|---|
| Agreed first | Open or comment on an issue and wait for a go-ahead before writing code |
| One change | One focused change per pull request, matching the surrounding code |
| Tested on real hardware | Device and Android version, console or Cloud, controller, steps, before and after; emulators alone don't count |
| Evidence | Logs, a screenshot or a video; required for streaming, audio, haptics and lightbar changes |
| AI disclosed | Name the tool and what it did; no AI-generated images, icons, audio or video |
| Clean | No tokens, account ids or registration files; no code from incompatible licences, Sony SDKs or proprietary sources |

Pull requests that don't meet these are closed without a full review. Details, and a prompt to give your AI
assistant, are in [CONTRIBUTING.md](CONTRIBUTING.md).

## Install

Download the latest APK from [Releases](../../releases) and install it (on a TV: via a USB stick, a file
manager or `adb install`).

## Build

```
cd android
./gradlew assembleRelease
```

The native parts (Chiaki's streaming library, Opus, decoders) build through the Android NDK / CMake setup in
`android/app`.

## Credits and licence

Chiaki TV is a fork of [CloudPad](https://github.com/Chazq2023/CloudPad-Android), which is a fork of
[Pylux](https://github.com/ForWard-Technologies-LLC/Pylux), built on [chiaki-ng](https://github.com/streetpea/chiaki-ng)
and the original [Chiaki](https://git.sr.ht/~thestr4ng3r/chiaki). Thanks to the whole Chiaki community.

The Home screen's floating particles are ported from [linkev](https://github.com/linkev)'s
[PlayStation-3-XMB](https://github.com/linkev/PlayStation-3-XMB) (MIT License).

Home's game music is decoded with [Alex Barney](https://github.com/Thealexbarney)'s
[LibAtrac9](https://github.com/Thealexbarney/LibAtrac9) (MIT License).

The method and limits for Remote Play above 100 Mbps come from [P5M](https://github.com/beecrepaldi-afk/P5M-mac).

Licensed under the GNU Affero General Public License v3.0 with the OpenSSL exception (see [COPYING](COPYING) and
[LICENSES](LICENSES)), like Chiaki. Parts from other projects keep their own licences (the XMB particle model, the
libraries in `third-party/`).

Chiaki TV is an unofficial project, not affiliated with or endorsed by Sony Interactive Entertainment. PlayStation,
PS5, PS4, DualSense and PS Plus are trademarks of Sony Interactive Entertainment.
