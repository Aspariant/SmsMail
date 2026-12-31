# Third-party code

## gsm2sip

`RootAudio.kt` (the MediaTek and Samsung call audio settings) and the Android 8 recorder workaround in `AudioPipe.kt` are based on gsm2sip, https://github.com/pulpoff/gsm2sip, used under this license:

    MIT License

    Copyright (c) 2026 pulpoff

    Permission is hereby granted, free of charge, to any person obtaining a copy
    of this software and associated documentation files (the "Software"), to deal
    in the Software without restriction, including without limitation the rights
    to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
    copies of the Software, and to permit persons to whom the Software is
    furnished to do so, subject to the following conditions:

    The above copyright notice and this permission notice shall be included in all
    copies or substantial portions of the Software.

    THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
    IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
    FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
    AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
    LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
    OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
    SOFTWARE.

## Linphone

SmsMail includes linphone-sdk 5.5.53 (liblinphone, mediastreamer2, oRTP, bctoolbox and the libraries they use), https://gitlab.linphone.org/BC/public/linphone-sdk, Copyright (c) Belledonne Communications SARL, under the GNU Affero General Public License, version 3 or later. SmsMail is under the same license.

`app/src/main/cpp/linphone/` holds unchanged header files from that release, needed to build `callcard.c`. Each file carries its own copyright notice.
