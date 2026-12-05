# Security policy

## Supported versions

Security fixes are shipped in the latest release. Please reproduce the problem on the newest version from [Releases](https://github.com/adxptived/grabbit/releases) before reporting.

## Reporting a vulnerability

Do **not** open a public issue for a security problem.

Use GitHub's private vulnerability reporting:

1. Open the [Security tab](https://github.com/adxptived/grabbit/security).
2. Choose **Report a vulnerability**.
3. Describe the issue, the affected version and Android version, and the steps to reproduce.

If private reporting is unavailable, open a regular issue that only asks for a private contact channel — without technical details or exploit steps.

Please include:

- app version (`Settings → About`) and Android version;
- device model and ABI, if relevant;
- what an attacker can achieve and under which conditions;
- a minimal proof of concept, if you have one.

Do not include real cookies, tokens, private links, personal files or other people's data. Redact them.

## Scope

In scope: the app code in this repository, its download pipeline, the built-in browser, storage handling and the update mechanism.

Out of scope: vulnerabilities in upstream components (yt-dlp, FFmpeg, aria2, QuickJS, AndroidX). Report those to the respective projects. Website-side restrictions and DRM bypass requests are not security issues.

## What to expect

Reports are reviewed as time permits. Once a fix is released, the report may be disclosed with credit, unless you ask to stay anonymous.
