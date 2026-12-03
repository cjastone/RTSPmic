# Third-party software

RTSPmic itself has no external service dependencies. What ships inside the APK:

| Component | Version | Purpose | Licence |
|---|---|---|---|
| Concentus (`io.github.jaredmdobson:concentus`) | 1.0.2 | Opus encoder (pure-Java port of libopus) | BSD-3-Clause-style, see below |
| Kotlin standard library (`org.jetbrains.kotlin:kotlin-stdlib`) | 2.2.x | Language runtime | Apache License 2.0 |
| Android platform APIs (`MediaCodec`, `AudioRecord`, `org.json`, Keystore...) | the device's | Audio capture, AAC encoding, JSON, credential encryption | Part of Android (AOSP, Apache 2.0) |

Test-only (not shipped): JUnit 5 and JUnit 4 (EPL 2.0), `kotlin-test` (Apache 2.0), `org.json:json` (JSON licence). ffmpeg is used on the developer PC as an independent test client; it is not part of the app.

## Concentus

Source: <https://github.com/lostromb/concentus> (Java port maintained as `jaredmdobson/concentus`). Licence text, as published with the library:

```
Copyright (c) by various holding parties, including (but not limited to):
Skype Limited, Xiph.Org Foundation, CSIRO, Microsoft Corporation,
Jean-Marc Valin, Gregory Maxwell, Mark Borgerding, Timothy B. Terriberry,
Logan Stromberg. All rights are reserved by their respective holders.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice, this
  list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright notice,
  this list of conditions and the following disclaimer in the documentation
  and/or other materials provided with the distribution.

* Neither the name of Internet Society, IETF or IETF Trust, nor the
  names of specific contributors, may be used to endorse or promote
  products derived from this software without specific prior written
  permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

Patent note: Opus is royalty-free, and its contributors grant patent licences for the format as published by the IETF (RFC 6716). AAC-LC encoding is performed by the
operating system's own codec on the user's device; this app does not bundle an AAC implementation.
