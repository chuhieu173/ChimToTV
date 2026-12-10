// Chèn vào đầu mọi tài liệu iframe của trình phát (xem PlayerActivity.shouldInterceptRequest),
// vào khung trên cùng khi app mở thẳng trang tập phim (chế độ pageMode), và vào trang phát HLS của app (hls.html).
// Nhận lệnh {chimto:'cmd'} qua postMessage, điều khiển <video>, báo trạng thái {chimto:'state'} lên khung cha.
// Khung không có <video> thì chuyển lệnh xuống iframe con, và chuyển trạng thái của con lên trên.
// Ở khung trên cùng: lưu trạng thái vào window.__chimtoState và cung cấp window.chimtoCmd() cho app gọi.
(function () {
  if (window.__chimtoAgent) return;
  window.__chimtoAgent = 1;
  if (typeof location !== 'undefined' && location && location.hostname && location.hostname.indexOf('streamfree') !== -1) {
    try {
      // Giữ hoặc mồi sẵn jwplayer.ttfbCache (hiệu lực 12h trong app.js của streamfree) để bỏ qua bước bắn XHR
      // đo tốc độ p21/p16-ad-sg.ibyteimg.com gây nghẽn tối đa 1500 ms trước khi xin playlist /hls/*.m3u8.
      var rawTtfb = localStorage.getItem('jwplayer.ttfbCache');
      var okTtfb = false;
      if (rawTtfb) {
        var parsedTtfb = JSON.parse(rawTtfb);
        okTtfb = parsedTtfb && typeof parsedTtfb.url === 'string' &&
          parsedTtfb.url.indexOf('ibyteimg.com') !== -1 &&
          (Date.now() - (parsedTtfb.time || 0)) < 39600000;
      }
      if (!okTtfb) {
        localStorage.setItem('jwplayer.ttfbCache', JSON.stringify({
          url: 'https://p16-ad-sg.ibyteimg.com',
          time: Date.now()
        }));
      }
    } catch (e) {}
  }
  var isTop = window.top === window;
  var userActed = false, restarted = false;
  // Màn hình khoá / Trung tâm điều khiển / tai nghe (bản iPad): tên phim do app gửi ('meta'), tập trước / sau bấm ở đó
  // báo lên app qua trạng thái (rs tăng dần, rc = 'next' | 'prev')
  var meta = null, remote = { seq: 0, cmd: null }, sessionSet = false;

  // Ẩn thanh điều khiển của jwplayer — app đã có thanh thời gian riêng điều khiển bằng remote.
  try {
    var st = document.createElement('style');
    st.textContent = '.jw-controlbar,.jw-title{display:none!important}' +
      // Video tràn ra ngoài khung (xem fitScreen): ghim vừa đúng khung, giữ tỉ lệ
      '.chimto-pin{position:fixed!important;left:0!important;top:0!important;right:auto!important;bottom:auto!important;' +
      'width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;' +
      'margin:0!important;transform:none!important;z-index:2147483646!important;background:#000!important}';
    (document.head || document.documentElement).appendChild(st);
  } catch (e) {}

  // Bộ đệm: JW Player (trình phát streamfree của yanhh3d / hoathinh3d.ee / hhkungfu) để preload "metadata" nên ép
  // hls.js maxMaxBufferLength = 1 → chỉ tải trước đúng một đoạn (đoạn dài 10–19 s) → mạng TV hụt một nhịp là đứng
  // hình. JW chỉ cho qua hlsjsConfig.onHlsInit (không cho maxBufferLength) và trang có onHlsInit riêng, nên bọc
  // jwplayer(...).setup: chạy onHlsInit của trang trước rồi nâng bộ đệm lên 120 s, bỏ qua lệnh ép về mức quá nhỏ
  // (vẫn để hls.js tự hạ khi TV hết bộ nhớ video), chỉ giữ 30 s đã xem cho đỡ tốn RAM.
  var BUFFER_INIT = 22, BUFFER_4K = 60, BUFFER_HD = 120, BUFFER_FLOOR = 10;
  var hlsList = [];
  function bigBuffer(hls) {
    if (!hls || !hls.config || hls.__chimtoBuf) return;
    hls.__chimtoBuf = 1;
    var c = hls.config, max = 600;
    // KHÔNG bật startFragPrefetch ở đây: streamfree gắn sẵn data-starttime (vd Mục Thần Ký = 136s); bật startFragPrefetch
    // khi startPosition còn ở -1 làm hls.js tải nhầm đoạn 0s (~18,5 MB 4K) rồi mới nhảy sang đoạn 136s (~18,5 MB nữa).
    c.maxBufferLength = BUFFER_INIT;
    c.backBufferLength = 30;
    try {
      Object.defineProperty(c, 'maxMaxBufferLength', {
        configurable: true, enumerable: true,
        get: function () { return max; },
        set: function (v) { if (v >= BUFFER_FLOOR) max = v; }
      });
    } catch (e) { c.maxMaxBufferLength = max; }
    window.__chimtoBuffer = c.maxBufferLength;
    hlsList.push(hls);
  }
  // Chỗ bắt đầu app báo trước (xem tiếp / đã đánh dấu nhạc mở đầu) HOẶC data-starttime của chính trang (vd Mục Thần Ký 136s):
  // khoá ngay startPosition cho hls.js tải thẳng đoạn đó, tuyệt đối không tải thừa đoạn 0s ở đầu tập.
  var START = window.__chimtoStart || 0;
  var cachedDomStart = -1;
  function domStartTime() {
    if (cachedDomStart >= 0) return cachedDomStart;
    try {
      var el = document.getElementById('hrm-player') || document.querySelector('[data-starttime]');
      var v = el && el.dataset ? Number(el.dataset.starttime || 0) : 0;
      if (v > 0) cachedDomStart = v;
      return v > 0 ? v : 0;
    } catch (e) { return 0; }
  }
  // JW có thể gọi hls.startLoad(0) hoặc startLoad(-1) trước khi áp starttime → ép lần tải đầu bắt đầu ngay ở targetStart
  function startAt(hls, targetPos) {
    var posSec = targetPos > 0 ? targetPos : START;
    if (!hls || !(posSec > 0) || hls.__chimtoStart) return;
    hls.__chimtoStart = 1;
    if (hls.config) hls.config.startPosition = posSec;
    var orig = hls.startLoad, first = true;
    if (typeof orig !== 'function') return;
    hls.startLoad = function (pos) {
      if (first) { first = false; if (!(pos > 0)) pos = posSec; }
      return orig.call(this, pos);
    };
  }
  function patchSetup(cfg) {
    if (!cfg || typeof cfg !== 'object') return cfg;
    cfg.autostart = true;
    cfg.preload = 'auto';
    var pageStart = 0;
    if (Array.isArray(cfg.playlist) && cfg.playlist[0] && Number(cfg.playlist[0].starttime) > 0) {
      pageStart = Number(cfg.playlist[0].starttime);
    } else if (Number(cfg.starttime) > 0) {
      pageStart = Number(cfg.starttime);
    } else {
      pageStart = domStartTime();
    }
    var effStart = START > 0 ? START : pageStart;
    if (START > 0) {
      cfg.starttime = START;
      if (Array.isArray(cfg.playlist)) cfg.playlist.forEach(function (p) { if (p && typeof p === 'object') p.starttime = START; });
    }
    var h = cfg.hlsjsConfig || (cfg.hlsjsConfig = {});
    var theirs = h.onHlsInit;
    h.onHlsInit = function (hls) {
      if (typeof theirs === 'function') try { theirs(hls); } catch (e) {}
      try { bigBuffer(hls); } catch (e) {}
      if (effStart > 0) try { startAt(hls, effStart); } catch (e) {}
    };
    return cfg;
  }
  function bindJwEvents(inst) {
    if (!inst || inst.__chimtoEvents) return;
    inst.__chimtoEvents = 1;
    try {
      if (typeof inst.once === 'function') {
        inst.once('ready', function () {
          if (!userActed && !adPlaying()) {
            try { inst.play(true); } catch (e) {}
          }
          pushNow();
        });
      }
      if (typeof inst.on === 'function') {
        inst.on('firstFrame', pushNow);
        inst.on('play', pushNow);
        inst.on('buffer', pushNow);
        inst.on('idle', pushNow);
      }
    } catch (e) {}
  }
  function wrapJw(jw) {
    if (typeof jw !== 'function' || jw.__chimto || typeof Proxy !== 'function') return jw;
    jw.__chimto = 1;
    return new Proxy(jw, {
      apply: function (target, self, args) {
        var api = Reflect.apply(target, self, args);
        if (api && typeof api.setup === 'function' && !api.__chimtoSetup) {
          var setup = api.setup;
          api.setup = function (cfg) {
            var res = setup.call(this, patchSetup(cfg));
            bindJwEvents(res || this || api);
            return res;
          };
          api.__chimtoSetup = 1;
        }
        return api;
      }
    });
  }
  if (window.jwplayer) {
    try { window.jwplayer = wrapJw(window.jwplayer); } catch (e) {}
  } else {
    try {
      var jwReal;
      Object.defineProperty(window, 'jwplayer', {
        configurable: true, enumerable: true,
        get: function () { return jwReal; },
        set: function (v) { jwReal = wrapJw(v); }
      });
    } catch (e) {}
  }
  function wrapHls(HlsCtor) {
    if (typeof HlsCtor !== 'function' || HlsCtor.__chimto || typeof Proxy !== 'function') return HlsCtor;
    HlsCtor.__chimto = 1;
    return new Proxy(HlsCtor, {
      construct: function (target, args, newTarget) {
        var inst = Reflect.construct(target, args, newTarget);
        try { bigBuffer(inst); } catch (e) {}
        var eff = START > 0 ? START : domStartTime();
        if (eff > 0) try { startAt(inst, eff); } catch (e) {}
        return inst;
      }
    });
  }
  if (window.Hls) {
    try { window.Hls = wrapHls(window.Hls); } catch (e) {}
  } else {
    try {
      var hlsReal;
      Object.defineProperty(window, 'Hls', {
        configurable: true, enumerable: true,
        get: function () { return hlsReal; },
        set: function (v) { hlsReal = wrapHls(v); }
      });
    } catch (e) {}
  }

  function video() {
    // Khung trên cùng của trang tập: nếu trình phát được chọn là iframe thì để iframe đó xử lý
    // (tránh nhầm sang video quảng cáo / xem trước nằm trong trang).
    var focus = document.querySelector('.chimto-focus');
    if (focus) return focus.tagName === 'VIDEO' ? focus : focus.querySelector('video');
    return document.querySelector('video');
  }
  // Quảng cáo của trình phát JW (vd NguonC chạy quảng cáo cá cược ~2 phút trước phim): báo app là đang quảng cáo
  // (app không coi là phim: không tua, không nhớ vị trí) và bỏ qua ngay khi trình phát cho phép.
  function adPlaying() { return !!document.querySelector('.jwplayer.jw-flag-ads'); }
  function skipAd() {
    var b = document.querySelector('.jw-skip.jw-skippable');
    if (b) { b.click(); return; }
    try { var p = window.jwplayer && window.jwplayer(); if (p && p.skipAd) p.skipAd(); } catch (e) {}
  }

  function notifyNative(msg) {
    if (window.__chimtoNative && window.__chimtoNative.onState) {
      try {
        window.__chimtoNative.onState(
          window.__chimtoLoad || 0,
          JSON.stringify(msg),
          window.__chimtoSubNote ? String(window.__chimtoSubNote) : ''
        );
      } catch (e) {}
    }
  }
  function up(msg) {
    if (isTop) {
      window.__chimtoState = msg;
      notifyNative(msg);
      return;
    }
    try { window.parent.postMessage(msg, '*'); } catch (e) {}
  }
  var pushTimer = 0;
  function pushNow() {
    if (pushTimer) return;
    pushTimer = setTimeout(function () {
      pushTimer = 0;
      var s = state();
      if (s) up(s);
    }, 16);
  }
  function down(msg) {
    var fs = document.getElementsByTagName('iframe');
    for (var i = 0; i < fs.length; i++) try { fs[i].contentWindow.postMessage(msg, '*'); } catch (e) {}
  }
  function state() {
    if (adPlaying()) return { chimto: 'state', ad: true };
    var v = video();
    if (!v) return null;
    // Khung hình rớt (TV giải mã / vẽ không kịp) — để app phân biệt "TV yếu" với "mạng chậm"
    var q = v.getVideoPlaybackQuality ? v.getVideoPlaybackQuality() : null;
    var t = v.currentTime || 0, ahead = 0;
    for (var i = 0; i < v.buffered.length; i++) {
      if (v.buffered.start(i) <= t + 0.5 && t < v.buffered.end(i)) ahead = v.buffered.end(i) - t;
    }
    // Khi app đã báo trước START (xem tiếp / bỏ intro) hoặc trang có data-starttime: ở sự kiện loadedmetadata đầu tiên
    // video.currentTime vẫn còn bằng 0 trước khi hls.js/JW kịp nhảy tới mốc bắt đầu → chưa báo ready:true để app không
    // gửi thêm lệnh seekTo thừa làm khựng giải mã; nếu trình phát bỏ qua START và nạp đệm từ 0s thì vẫn nhả ngay để app tua.
    var effTarget = START > 0 ? START : domStartTime();
    var bufNearTarget = v.buffered.length > 0 && v.buffered.start(0) >= effTarget - 25;
    var preSeek = effTarget > 10 && t < 2 && (v.seeking || (v.readyState < 3 && (!v.buffered.length || bufNearTarget)));
    return {
      chimto: 'state', ready: v.readyState > 0 && !preSeek, t: t,
      d: isFinite(v.duration) ? v.duration : 0, paused: v.paused, ended: v.ended,
      waiting: !v.paused && (v.readyState < 3 || !!v.seeking),
      df: q ? q.droppedVideoFrames : (v.webkitDroppedFrameCount || 0),
      tf: q ? q.totalVideoFrames : (v.webkitDecodedFrameCount || 0),
      ahead: Math.round(ahead), buf: window.__chimtoBuffer || 0,
      err: window.__chimtoErr || '', // trang phát HLS của app (hls.html) báo lỗi hẳn
      rate: v.playbackRate,
      // Khung phim (cửa sổ hình trong hình theo đúng tỉ lệ) + đang ở cửa sổ hình trong hình của Safari (bản iPad)
      vw: v.videoWidth || 0, vh: v.videoHeight || 0,
      pip: v.webkitPresentationMode === 'picture-in-picture' || document.pictureInPictureElement === v,
      rs: remote.seq, rc: remote.cmd,
      // Khung video trong khung trang (gỡ lỗi): ngang × cao của trang, vị trí / cỡ video, kiểu co giãn, đã ghim chưa
      box: [window.innerWidth, window.innerHeight].concat((function (r) {
        return [Math.round(r.left), Math.round(r.top), Math.round(r.width), Math.round(r.height)];
      })(v.getBoundingClientRect()), getComputedStyle(v).objectFit, v.classList.contains('chimto-pin'))
    };
  }

  // Media Session: WebKit (Safari / iPad) đưa tên phim, ảnh và các nút này lên màn hình khoá, Trung tâm điều khiển,
  // AirPods (chạm hai lần: tập sau). WebView của Android TV không dùng tới — đặt cũng không sao.
  function session() {
    var ms = navigator.mediaSession;
    if (!ms) return;
    sessionSet = true;
    if (meta && window.MediaMetadata) try { ms.metadata = new MediaMetadata(meta); } catch (e) {}
    function remoteCmd(c) { remote.seq++; remote.cmd = c; var s = state(); if (s) up(s); }
    var acts = {
      play: function () { userActed = true; var x = video(); if (x) play(x); },
      pause: function () { userActed = true; var x = video(); if (x) x.pause(); },
      seekbackward: function (d) { var x = video(); if (x) x.currentTime = Math.max(0, x.currentTime - ((d && d.seekOffset) || 10)); },
      seekforward: function (d) {
        var x = video(); if (!x) return;
        var max = isFinite(x.duration) ? x.duration - 1 : 1e9;
        x.currentTime = Math.min(max, x.currentTime + ((d && d.seekOffset) || 10));
      },
      seekto: function (d) { var x = video(); if (x && d && isFinite(d.seekTime)) x.currentTime = d.seekTime; },
      previoustrack: function () { remoteCmd('prev'); },
      nexttrack: function () { remoteCmd('next'); }
    };
    for (var k in acts) try { ms.setActionHandler(k, acts[k]); } catch (e) {}
  }
  // Hình trong hình của trình duyệt (bản iPad: WebKit; Android dùng hình trong hình của cả màn hình app)
  function pip(v, on) {
    try {
      if (v.webkitSetPresentationMode) { v.webkitSetPresentationMode(on ? 'picture-in-picture' : 'inline'); return; }
      if (on && v.requestPictureInPicture) { var p = v.requestPictureInPicture(); if (p && p.catch) p.catch(function () {}); }
      else if (!on && document.exitPictureInPicture && document.pictureInPictureElement) document.exitPictureInPicture();
    } catch (e) {}
  }
  function play(v) {
    // JW Player còn ở màn "bấm để phát" (trình phát không tự phát, vd NguonC) → nhờ JW phát để nó tắt màn đó
    try {
      var jw = window.jwplayer && window.jwplayer();
      if (jw && jw.getState && jw.getState() === 'idle') { jw.play(); return; }
    } catch (e) {}
    var p = v.play(); if (p && p.catch) p.catch(function () {});
  }

  function handle(m) {
    var v = video();
    if (!v) { down(m); return; }
    // Chỉ phím phát / dừng mới tắt tự phát (lệnh tua có thể là app tua tới chỗ xem dở ngay lúc mở)
    if (m.cmd === 'toggle' || m.cmd === 'play' || m.cmd === 'pause') userActed = true;
    switch (m.cmd) {
      case 'toggle': if (v.paused) play(v); else v.pause(); break;
      case 'play': play(v); break;
      case 'pause': v.pause(); break;
      case 'seek':
        var max = isFinite(v.duration) ? v.duration - 1 : 1e9;
        v.currentTime = Math.max(0, Math.min(max, v.currentTime + m.arg));
        break;
      case 'seekTo': v.currentTime = m.arg; break;
      case 'rate': want.rate = m.arg; applyView(v); break;
      case 'fit': want.fit = m.arg; applyView(v); break;
      case 'pip': pip(v, !!m.arg); break;
      case 'meta': meta = m.arg; session(); break;
    }
    var s = state(); if (s) up(s);
  }

  window.addEventListener('message', function (e) {
    var m = e.data;
    if (!m || typeof m !== 'object') return;
    if (m.chimto === 'state') { if (e.source !== window) up(m); return; }
    if (m.chimto === 'cmd') handle(m);
  });
  if (isTop) window.chimtoCmd = function (c, a) { handle({ chimto: 'cmd', cmd: c, arg: a }); return true; };
  // Bản iPad gọi thẳng trong khung có <video> (hình trong hình cần "người dùng vừa bấm", qua postMessage thì mất):
  // trả true nếu khung này có video
  window.__chimtoHere = function (c, a) { if (!video()) return false; handle({ chimto: 'cmd', cmd: c, arg: a }); return true; };

  // Gỡ kẹt: một số trình phát (MSE) treo ở trạng thái "đang tua" dù dữ liệu phía trước đã tải xong
  // (hay gặp khi lệnh xem tiếp trùng lúc trình phát tự bỏ qua giới thiệu). Đứng yên ≥ 4 giây → đẩy nhẹ 0,5 giây.
  // Tốc độ / khung hình người xem chọn trong app (null = để trình phát tự lo). Đặt lại mỗi giây: trình phát như JW
  // đặt lại tốc độ / kiểu co giãn khi đổi nguồn hoặc tua.
  var want = { rate: null, fit: null };
  // Màn dài hơn 16:9 (điện thoại 20:9): nhiều trang phát đặt khung video theo bề ngang (cao = ngang × 9/16) → khung cao
  // hơn màn, phần dưới phim bị cắt. Khung video tràn ra ngoài khung trang thì ghim vừa đúng khung (.chimto-pin), hình giữ
  // tỉ lệ (viền đen hai bên). TV 16:9 không tràn nên không đổi gì.
  function fitScreen(v) {
    if (v.classList.contains('chimto-pin')) return;
    var r = v.getBoundingClientRect(), W = window.innerWidth, H = window.innerHeight;
    if (!W || !H || r.width < 50 || r.height < 50) return;
    if (r.bottom > H + 2 || r.right > W + 2 || r.top < -2 || r.left < -2) v.classList.add('chimto-pin');
  }
  function applyView(v) {
    if (!v) return;
    if (want.rate && Math.abs(v.playbackRate - want.rate) > 0.01) v.playbackRate = want.rate;
    fitScreen(v);
    // Đã ghim mà người xem chưa chọn khung hình: luôn giữ tỉ lệ (trang có thể đặt cover / fill cho khung cũ của nó)
    var pinned = v.classList.contains('chimto-pin');
    if (want.fit === null && !pinned) return;
    // Lấp đầy: video rộng (21:9) phóng cho hết viền đen trên / dưới, cắt bớt hai bên
    var fit = want.fit ? 'cover' : 'contain';
    if (v.style.getPropertyValue('object-fit') !== fit) v.style.setProperty('object-fit', fit, 'important');
  }

  var lastT = -1, still = 0;
  function buffered(v, t) {
    for (var i = 0; i < v.buffered.length; i++) if (v.buffered.start(i) <= t && t < v.buffered.end(i)) return true;
    return false;
  }
  function unstick(v) {
    if (!v || v.paused || v.ended) { still = 0; return; }
    still = Math.abs(v.currentTime - lastT) < 0.01 ? still + 1 : 0;
    lastT = v.currentTime;
    if (still >= 4 && buffered(v, v.currentTime + 0.5)) { v.currentTime = v.currentTime + 0.5; still = 0; }
  }

  var rampTimer = 0, smoothSec = 0;
  function rampBuffers() {
    var v = video();
    if (!v || v.paused || v.ended || v.readyState < 3) return;
    var is4k = (v.videoHeight || 0) >= 1440 || (v.videoWidth || 0) >= 3200;
    var target = is4k ? BUFFER_4K : BUFFER_HD;
    for (var i = 0; i < hlsList.length; i++) {
      var c = hlsList[i] && hlsList[i].config;
      if (c && c.maxBufferLength !== target) {
        c.maxBufferLength = target;
        window.__chimtoBuffer = target;
      }
    }
  }
  function scheduleRamp() {
    if (rampTimer) clearTimeout(rampTimer);
    rampTimer = setTimeout(function () {
      rampTimer = 0;
      rampBuffers();
    }, 4000);
  }
  function cancelRamp() {
    smoothSec = 0;
    if (rampTimer) { clearTimeout(rampTimer); rampTimer = 0; }
  }

  ['loadedmetadata', 'loadeddata', 'canplay', 'seeked'].forEach(function (ev) {
    document.addEventListener(ev, function (e) {
      var t = e && e.target;
      if (!t || t.tagName !== 'VIDEO') return;
      if (!userActed && !adPlaying()) {
        var v = video();
        if (v && v.paused && !v.ended) play(v);
      }
      pushNow();
    }, true);
  });
  ['playing', 'waiting', 'pause', 'ended', 'error'].forEach(function (ev) {
    document.addEventListener(ev, function (e) {
      var t = e && e.target;
      if (!t || t.tagName !== 'VIDEO') return;
      if (ev === 'playing') {
        applyView(video());
        scheduleRamp();
      } else {
        cancelRamp();
      }
      pushNow();
    }, true);
  });

  setInterval(function () {
    var v = video();
    if (adPlaying()) { skipAd(); smoothSec = 0; }
    else {
      unstick(v);
      applyView(v);
      if (v && !v.paused && !v.ended && v.readyState >= 3) {
        if (++smoothSec >= 4) rampBuffers();
      } else {
        smoothSec = 0;
      }
    }
    if (!sessionSet && v) session();
    // NguonC tự hỏi "Tiếp tục xem?" và chờ bấm (remote không bấm được trong iframe): app đã tự nhớ chỗ xem dở
    // và tua tới đó khi phim chạy → chọn "Xem lại từ đầu"
    var restart = !restarted && document.querySelector('.stream-resume #restartBtn');
    if (restart && restart.getBoundingClientRect().width > 0) { restarted = true; restart.click(); }
    var s = state(); if (s) up(s);
  }, 1000);

  // Tự phát khi trình phát sẵn sàng; dừng thử khi đã chạy hoặc người xem đã bấm phím.
  var tries = 0;
  var auto = setInterval(function () {
    var v = video();
    if (userActed || ++tries > 90 || (v && v.currentTime > 0.5 && !v.paused)) { clearInterval(auto); return; }
    if (adPlaying()) return;
    if (v && v.readyState > 0 && v.paused && !v.ended) play(v);
    else {
      try {
        var jw = window.jwplayer && window.jwplayer();
        if (jw && jw.getState && jw.getState() === 'idle') jw.play(true);
      } catch (e) {}
    }
  }, 1000);
})();
