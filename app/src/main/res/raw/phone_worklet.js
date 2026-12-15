// SmsMail phone page audio. Runs on Safari's audio thread.
// Wire format both ways: 16 kHz mono 16-bit PCM, 320 samples (20 ms) per frame.

// Microphone -> 16 kHz frames. Averages the input samples that fall into each
// output sample (a simple low-pass), which works for 48 kHz and 44.1 kHz alike.
class SmsMailMic extends AudioWorkletProcessor {
  constructor() {
    super();
    this.ratio = sampleRate / 16000;
    this.t = 0; this.acc = 0; this.cnt = 0;
    this.buf = new Int16Array(320); this.n = 0;
  }
  process(inputs) {
    const ch = inputs[0] && inputs[0][0];
    if (!ch) return true;
    for (let i = 0; i < ch.length; i++) {
      this.acc += ch[i]; this.cnt++; this.t += 1;
      if (this.t >= this.ratio) {
        this.t -= this.ratio;
        let v = this.acc / this.cnt;
        this.acc = 0; this.cnt = 0;
        v = v > 1 ? 1 : (v < -1 ? -1 : v);
        this.buf[this.n++] = v < 0 ? v * 32768 : v * 32767;
        if (this.n === 320) {
          this.port.postMessage(this.buf.buffer, [this.buf.buffer]);
          this.buf = new Int16Array(320); this.n = 0;
        }
      }
    }
    return true;
  }
}
registerProcessor('smsmail-mic', SmsMailMic);

// 16 kHz frames -> speaker. Keeps 60-160 ms buffered: starts after 3 frames,
// drops the oldest beyond 8, so a Wi-Fi hiccup never leaves the call behind.
class SmsMailPlay extends AudioWorkletProcessor {
  constructor() {
    super();
    this.q = []; this.cur = null; this.ci = 0;
    this.step = 16000 / sampleRate; this.frac = 0; this.a = 0; this.b = 0;
    this.playing = false;
    this.port.onmessage = (e) => {
      if (e.data === 'clear') { this.q = []; this.cur = null; this.playing = false; return; }
      this.q.push(new Int16Array(e.data));
      while (this.q.length > 8) this.q.shift();
    };
  }
  next() {
    if (!this.cur || this.ci >= this.cur.length) {
      this.cur = this.q.shift() || null; this.ci = 0;
      if (!this.cur) return null;
    }
    return this.cur[this.ci++] / 32768;
  }
  process(inputs, outputs) {
    const out = outputs[0][0];
    if (!this.playing && this.q.length >= 3) this.playing = true;
    if (!this.playing) { out.fill(0); return true; }
    for (let i = 0; i < out.length; i++) {
      this.frac += this.step;
      while (this.frac >= 1) {
        this.frac -= 1;
        const s = this.next();
        if (s === null) { this.playing = false; break; }
        this.a = this.b; this.b = s;
      }
      if (!this.playing) { out.fill(0, i); break; }
      out[i] = this.a + (this.b - this.a) * this.frac;
    }
    return true;
  }
}
registerProcessor('smsmail-play', SmsMailPlay);
