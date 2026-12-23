# Contributing to Chiaki TV

Thanks for wanting to help. There are three ways to do it, and the first two are the most useful.

## 1. Report bugs

[Open a bug report](../../issues/new/choose) and fill in the form: device, Android version, console, Remote Play
or Cloud, what you did and what happened. Attach a problem report from the app (**About › Report a problem**) if you can;
it has the logs we need, with PSN account ids masked.

## 2. Suggest features

[Suggest a feature](../../issues/new/choose). Say what you want to do and why, not only how. Ideas are welcome,
even if you can't build them yourself.

## 3. Contribute code

Code is welcome **only if it is tested, proven to work, and fits cleanly into this repo.** Many open-source
projects have stopped accepting outside pull requests altogether, because they were flooded with untested,
machine-written changes nobody could review. We'd rather keep the door open, so these rules are firm. A pull
request that doesn't follow them is closed without a full review.

### Before you write code

- **Open an issue first** (or comment on an existing one) and wait for a go-ahead. Pull requests not tied to an
  agreed issue are closed. Tiny fixes (a typo, a one-line crash fix with an obvious cause) are the exception.
- **One change per pull request.** No drive-by refactors, reformatting or renames mixed into a fix.
- **Match the surrounding code**: its style, naming and comment density. Keep the diff as small as the change.

### What a pull request must include

1. **What and why, in your own words.** Short and specific. No generated summaries.
2. **Proof it was tested on real hardware.** Emulators alone don't count. Write down:
   - the device(s) and Android version (TV / TV stick / tablet / phone),
   - the console and firmware, or Cloud (PS5 games / PS4–PS3 catalog),
   - the controller(s) and how they're connected,
   - what you tested, step by step, and what you saw before and after the change.
3. **Evidence**: logs, a screenshot or a short video. Changes to streaming, audio, haptics, the lightbar or
   other DualSense output need before/after evidence from a real controller.
4. **It builds** (`cd android && ./gradlew assembleDebug`) with no new warnings in the code you touched.

### AI tools

AI assistants are allowed. This project uses them too, but **you** are responsible for what you submit.

- **Disclose it**: name the tool and what it did (e.g. "Claude wrote the first draft of the parser, I rewrote the
  error handling and tested it on a Shield TV").
- **Test it like any other code.** Untested AI output is closed, no exceptions.
- **No AI-generated images, icons, audio or video.** Code and text only.
- Issues and pull request descriptions must be reviewed and trimmed by you, not pasted straight from a chatbot.

### Things we can't accept

- Code you don't have the right to contribute: anything copied from projects with an incompatible licence, from
  Sony SDKs, leaked or proprietary code, or firmware binaries. Chiaki TV is AGPL-3.0-only (with the OpenSSL
  exception); your contribution is licensed the same way.
- Personal data of any kind: PSN tokens, account ids, console registration files, or logs that contain them.
- Features that only work against Sony's terms in a way that puts users' accounts at risk.

### Using an AI assistant? Give it this prompt

Paste this at the start of your session so its output fits the rules above:

```text
You are helping me prepare a contribution to Chiaki TV, an Android TV / tablet PlayStation Remote Play and cloud
streaming client (Kotlin + Jetpack Compose UI, C streaming library based on Chiaki, AGPL-3.0-only with the OpenSSL
exception). The maintainers only accept changes that are tested on real hardware and fit cleanly into the repo.

Rules for everything you produce:
1. Work only on the one change described in the agreed GitHub issue I give you. No unrelated refactors,
   reformatting, renames or "while I'm here" improvements.
2. Read the files you change before editing them, and match their existing style, naming and comment density.
   Keep the diff as small as the change allows.
3. Never invent APIs, protocol fields, byte offsets or constants. If something isn't known from the code or a
   source I give you, say so and stop, instead of guessing.
4. Do not copy code from other projects unless I confirm its licence is compatible with AGPL-3.0. Never use Sony
   SDK, leaked or proprietary code.
5. Never put tokens, account ids, console registration data or other personal data in code, logs or test files.
6. Do not generate images, icons, audio or video.
7. After the change, give me: (a) a plain list of the files changed and why, (b) a step-by-step test plan I can
   run on a real device, console and DualSense, including what I should see before and after, and (c) the build
   command (cd android && ./gradlew assembleDebug). Do not claim anything works: I will test it myself.
8. Keep any text meant for the pull request short and factual. I will rewrite it in my own words.
```

### After you open the pull request

A maintainer may ask for changes, more testing, or decide the change doesn't fit the app. That's not personal:
every merged change has to be maintained for a long time, on many devices.
