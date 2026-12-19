/* 语音能力（carcmd 8091）：听 + 说
 *
 *   VOICE.say('已切换到运动模式')   车机 TTS 播报（即发即忘）
 *   VOICE.sayStop()                停止播报
 *   VOICE.hornPlay('/storage/01C5-7ADB/车外音/测试1.wav', loop)  车外喇叭播 U 盘音频
 *   VOICE.hornStop()               停掉车外喇叭
 *   VOICE.voiceOn(fn)              订阅语音事件；fn({seq,ts,tag,text,verdict,domain,semantic})
 *   VOICE.voiceOff(fn)             取消订阅
 *   VOICE.start()                  开 SSE 长连接（幂等；断线 EventSource 自动重连）
 *   VOICE.state()                  1=已连 / 0=未连
 *
 * carcmd 固定监听 127.0.0.1:8091（独立 app，端口不可配）。
 * 不能走 8090 转发：ov.dash 的 HTTP 是单线程串行，SSE 长连接会把 /json 轮询全堵死。
 */
var VOICE = (function () {
  'use strict';

  var BASE = 'http://127.0.0.1:8091';
  var cbs = [], es = null, conn = 0;

  /** 说一句（即发即忘） */
  function say(text) {
    if (!text) return;
    fetch(BASE + '/say?text=' + encodeURIComponent(text)).catch(function () {});
  }

  /** 合成并播放：把文本合成到 file.wav，合成完自动播（carcmd /synth?play=1）；cb(ok) 可选 */
  function synth(text, file, cb) {
    if (!text || !file) return;
    fetch(BASE + '/synth?text=' + encodeURIComponent(text)
        + '&file=' + encodeURIComponent(file) + '&play=1')
      .then(function (r) { return r.json(); })
      .then(function (j) { if (cb) cb(!!(j && j.ok)); })
      .catch(function () { if (cb) cb(false); });
  }

  /** carcmd 在不在：GET /ping 能通就算可用，cb(ok) */
  function ping(cb) {
    fetch(BASE + '/ping').then(function (r) { return r.json(); })
      .then(function (j) { if (cb) cb(!!(j && j.ok)); })
      .catch(function () { if (cb) cb(false); });
  }

  function sayStop() {
    fetch(BASE + '/say?stop=1').catch(function () {});
  }

  /** 车外喇叭播 U 盘音频：path=绝对路径；loop=true 循环；cb(ok) 可选（即发即忘时不传） */
  function hornPlay(path, loop, cb) {
    if (!path) return;
    var url = BASE + '/cv?play=' + encodeURIComponent(path) + (loop ? '&loop=1' : '');
    if (typeof cb !== 'function') { fetch(url).catch(function () {}); return; }
    fetch(url).then(function (r) { return r.json(); })
      .then(function (j) { cb(!!(j && j.ok)); })
      .catch(function () { cb(false); });
  }

  /** 停掉正在播的车外音频 */
  function hornStop() {
    fetch(BASE + '/cv?stop=1').catch(function () {});
  }

  function voiceOn(fn) {
    if (typeof fn === 'function') cbs.push(fn);
  }

  function voiceOff(fn) {
    cbs = cbs.filter(function (f) { return f !== fn; });
  }

  /** 开 SSE；幂等，没 EventSource 的环境自动跳过 */
  function start() {
    if (es || typeof EventSource === 'undefined') return;
    es = new EventSource(BASE + '/voice/stream');
    es.onopen = function () { conn = 1; };
    es.onerror = function () { conn = 0; };          /* EventSource 自带重连 */
    es.onmessage = function (e) {
      var ev;
      try { ev = JSON.parse(e.data); } catch (x) { return; }
      for (var i = 0; i < cbs.length; i++) {
        try { cbs[i](ev); } catch (x) {}
      }
    };
  }

  function state() { return conn; }

  return { say: say, synth: synth, ping: ping, sayStop: sayStop,
           hornPlay: hornPlay, hornStop: hornStop,
           voiceOn: voiceOn, voiceOff: voiceOff,
           start: start, state: state };
})();
