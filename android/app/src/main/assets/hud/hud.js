/* J.A.R.V.I.S. wall-panel HUD. Native side: window.Android (MainActivity.Bridge). */
(() => {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const native = window.Android || mockBridge();

  // ---------------------------------------------------------------- state
  const MODES = {
    idle:      { color: [0, 216, 255],   spin: 1.0, pulse: 0.5, label: "ONLINE" },
    listening: { color: [61, 255, 184],  spin: 1.8, pulse: 1.6, label: "LISTENING" },
    thinking:  { color: [185, 140, 255], spin: 3.4, pulse: 2.4, label: "THINKING" },
    speaking:  { color: [0, 229, 255],   spin: 1.4, pulse: 3.6, label: "SPEAKING" },
    focus:     { color: [255, 154, 31],  spin: 0.6, pulse: 0.3, label: "FOCUS" },
  };
  let mode = "idle", level = 0, focusEndsAt = 0, devices = [], partialEl = null, weather = null, status = {};
  let roomTemp = null, roomHum = null, present = false, reminders = [], curMood = "neutral";

  // ---------------------------------------------------------------- Sofia (3D avatar)
  let avatar = null, speakWords = [], speakFallback = 0, speaking = false, lastLook = 0, lookIdleSince = 0;
  const MOOD_LABEL = { neutral: "NEUTRAL", happy: "HAPPY", sad: "SAD", angry: "ALERT", fear: "WORRIED", disgust: "UNIMPRESSED", love: "WARM", sleep: "RESTING" };
  window.hud = window.hud || {};
  window.hud.avatarReady = (head) => {
    avatar = head; window.sofia = head;
    $("avatar-fallback").classList.toggle("hidden", !!head);
    if (head) { applyMode(); setMood("neutral"); }
  };
  function setMood(m) {
    if (!avatar) return;
    try { avatar.setMood(m); $("mood-label").textContent = MOOD_LABEL[m] || m.toUpperCase(); } catch (e) {}
  }
  // ---- hand gestures while she speaks, picked by mood ----
  let moodFade = 0, gestureTimers = [], lastGesture = "";
  const GESTURES = {
    happy: ["thumbup", "handup", "ok"], love: ["namaste", "handup"], sad: ["namaste"], fear: ["shrug"],
    angry: ["index"], disgust: ["thumbdown", "shrug"], neutral: ["index", "handup"], sleep: [],
  };
  function pickGesture() {
    const list = GESTURES[curMood] || GESTURES.neutral; if (!list.length) return null;
    const options = list.length > 1 ? list.filter((g) => g !== lastGesture) : list;
    return (lastGesture = options[Math.floor(Math.random() * options.length)]);
  }
  function gestureAt(ms, dur) {
    gestureTimers.push(setTimeout(() => {
      const g = speaking && pickGesture(); if (!g || !avatar) return;
      try { avatar.playGesture(g, dur, Math.random() < 0.5, 700); } catch (e) {}
    }, ms));
  }
  function planGestures(words) {
    stopGestures(false);
    if (!avatar || words < 3) return;
    if (curMood === "neutral" && words < 12 && Math.random() < 0.5) return;   // calm short answers: hands mostly still
    const talkMs = words * 380;                                                  // about how long she will talk
    gestureAt(350, Math.min(2.6, Math.max(1.4, talkMs / 2600)));
    if (talkMs > 7000) gestureAt(talkMs * 0.5, 2.2);                             // long answers get a second one
    if (talkMs > 16000) gestureAt(talkMs * 0.8, 2);
  }
  function stopGestures(release = true) {
    gestureTimers.forEach(clearTimeout); gestureTimers = [];
    if (release && avatar) { try { avatar.stopGesture(800); } catch (e) {} }
  }
  // Visemes for one word, same timing math as the library's audio path (which we can't use: the voice
  // comes from Android TTS, not Web Audio). Times are relative ms; queued against the avatar's clock.
  function visemeAnims(word, time, duration) {
    const out = [];
    try {
      const val = avatar.lipsyncWordsToVisemes(avatar.lipsyncPreProcessText(word, "en"), "en");
      const n = val && val.visemes ? val.visemes.length : 0;
      if (!n) return out;
      const dTotal = val.times[n - 1] + val.durations[n - 1];
      const overdrive = Math.min(duration, Math.max(0, duration - n * 150));
      const level = 0.6 + (duration ? overdrive / duration : 0) * 0.4;
      duration = Math.min(duration, n * 200);
      if (dTotal <= 0) return out;
      for (let j = 0; j < n; j++) {
        const t = time + (val.times[j] / dTotal) * duration, d = (val.durations[j] / dTotal) * duration, v = val.visemes[j];
        out.push({ template: { name: "viseme" }, ts: [t - Math.min(60, 2 * d / 3), t + Math.min(25, d / 2), t + d + Math.min(60, d / 2)],
                   vs: { ["viseme_" + v]: [null, v === "PP" || v === "FF" ? 0.9 : level, 0] } });
      }
    } catch (e) {}
    return out;
  }
  function queueAnims(anims) {
    if (!avatar || !anims.length) return;
    const base = avatar.animClock, delay = Math.abs(Math.min(0, ...anims.map((x) => Math.min(...x.ts))));
    for (const x of anims) { x.ts = x.ts.map((t) => base + t + delay); avatar.animQueue.push(x); }
  }
  const wordMs = (w) => 70 + 55 * w.replace(/[^a-z]/gi, "").length;
  // one word of lip-sync, timed by the real TTS word callback
  function lipWord(i) {
    const w = speakWords[i]; if (!avatar || !w) return;
    clearTimeout(speakFallback); speakFallback = 0;
    queueAnims(visemeAnims(w, 0, wordMs(w)));
  }
  // whole sentence with estimated timings when the TTS engine gives no word callbacks
  function lipFallback() {
    if (!avatar || !speaking) return;
    let t = 0, anims = [];
    for (const w of speakWords) { anims = anims.concat(visemeAnims(w, t, wordMs(w))); t += wordMs(w) + 50; }
    queueAnims(anims);
  }
  function followFace(now) {
    if (!avatar || now - lastLook < 250) return;
    lastLook = now;
    const face = camTracks.length ? camTracks.reduce((a, b) => (b.w > a.w ? b : a)) : null;
    const rect = $("avatar-wrap").getBoundingClientRect();
    if (face) {
      lookIdleSince = 0;
      const cx = face.x + face.w / 2, cy = face.y + face.h / 2;
      const x = rect.left + rect.width * (0.5 + (cx - 0.5) * 0.85);
      const y = rect.top + rect.height * (0.3 + (cy - 0.5) * 0.45);
      try { avatar.lookAt(x, y, 240); } catch (e) {}
    } else if (!lookIdleSince) { lookIdleSince = now; try { avatar.lookAtCamera(600); } catch (e) {} }
  }
  function applyMode() {
    const effective = focusEndsAt && mode === "idle" ? "focus" : mode;
    const m = MODES[effective];
    document.documentElement.style.setProperty("--accent", `rgb(${m.color.join(",")})`);
    const wrap = $("avatar-wrap"); wrap.className = "avatar-wrap " + mode;
    $("mode-label").textContent = m.label;
    if (mode !== "thinking") $("brain-label").className = "brain-label";   // only shown while she thinks
  }
  function showBrain(e) {
    const el = $("brain-label");
    const where = { quick: "BUILT-IN", tab: "ON THE TAB", online: "ONLINE" }[e.where] || "";
    el.innerHTML = `<i></i><span>${where}</span><b></b>`;
    el.querySelector("b").textContent = e.where === "quick" ? "NO AI NEEDED" : String(e.name || "").toUpperCase();
    el.className = "brain-label show " + (e.where || "");
  }
  function frame(now) {
    requestAnimationFrame(frame);
    level *= 0.9;
    followFace(now);
    drawCam(now);
  }

  // ---------------------------------------------------------------- vision canvas
  const cam = $("cam"), cctx = cam.getContext("2d");
  function fitCam() { const r = cam.getBoundingClientRect(); if (r.width > 0) { cam.width = Math.round(r.width); cam.height = Math.round(r.height); } }
  window.addEventListener("resize", fitCam); setTimeout(fitCam, 50);
  const camImg = new Image();
  let camTracks = [], camMirror = true, camW = 16, camH = 9, lastFrameAt = 0, camLoaded = false, camDirty = false, lastCamDraw = 0;
  camImg.onload = () => { camLoaded = true; camDirty = true; };
  function drawCam(now) {
    const W = cam.width, H = cam.height;
    const live = now - lastFrameAt < 2500 && camLoaded;
    $("cam-idle").classList.toggle("hidden", live);
    if (!live) { if (camDirty) { cctx.fillStyle = "#000814"; cctx.fillRect(0, 0, W, H); camDirty = false; } return; }
    if (!camDirty && now - lastCamDraw < 90) return;      // redraw on new frames, else ~11 fps for the sweep
    camDirty = false; lastCamDraw = now;
    cctx.save();
    if (camMirror) { cctx.translate(W, 0); cctx.scale(-1, 1); }
    // contain-fit: the whole field of view, letterboxed, never cropped
    cctx.fillStyle = "#000814"; cctx.fillRect(0, 0, W, H);
    const s = Math.min(W / camImg.width, H / camImg.height), dw = camImg.width * s, dh = camImg.height * s;
    cctx.drawImage(camImg, (W - dw) / 2, (H - dh) / 2, dw, dh);
    cctx.restore();
    // cyan tint + scanlines + sweep
    cctx.fillStyle = "rgba(0,120,160,0.16)"; cctx.fillRect(0, 0, W, H);
    cctx.fillStyle = "rgba(0,0,0,0.18)";
    for (let y = 0; y < H; y += 3) cctx.fillRect(0, y, W, 1);
    const sweep = ((now / 2200) % 1) * H;
    const grad = cctx.createLinearGradient(0, sweep - 30, 0, sweep);
    grad.addColorStop(0, "rgba(0,216,255,0)"); grad.addColorStop(1, "rgba(0,216,255,0.22)");
    cctx.fillStyle = grad; cctx.fillRect(0, sweep - 30, W, 30);
    // face brackets (track boxes are already in mirrored/panel coordinates)
    const ox = (W - dw) / 2, oy = (H - dh) / 2;
    for (const t of camTracks) {
      const x = ox + t.x * dw, y = oy + t.y * dh, w = t.w * dw, h = t.h * dh;
      const col = t.known ? "#3dffb8" : t.identified ? "#ff5a5a" : "#00d8ff";
      cctx.strokeStyle = col; cctx.lineWidth = 2;
      const L = Math.min(w, h) * 0.25;
      const corner = (cx, cy, dx, dy) => { cctx.beginPath(); cctx.moveTo(cx + dx * L, cy); cctx.lineTo(cx, cy); cctx.lineTo(cx, cy + dy * L); cctx.stroke(); };
      corner(x, y, 1, 1); corner(x + w, y, -1, 1); corner(x, y + h, 1, -1); corner(x + w, y + h, -1, -1);
      // label
      const label = (t.label || "") + (t.motion && t.motion !== "still" ? "  ·  " + t.motion.toUpperCase() : "");
      cctx.font = "600 11px Rajdhani, sans-serif";
      const tw = cctx.measureText(label).width + 12;
      cctx.fillStyle = "rgba(2,10,18,0.85)"; cctx.fillRect(x, y - 18, tw, 16);
      cctx.fillStyle = col; cctx.fillText(label, x + 6, y - 6);
      // direction arrow
      if (t.motion === "moving left" || t.motion === "moving right") {
        const dir = t.motion === "moving left" ? -1 : 1, ax = x + w / 2 + dir * (w / 2 + 14), ay = y + h / 2;
        cctx.fillStyle = col; cctx.beginPath(); cctx.moveTo(ax + dir * 8, ay); cctx.lineTo(ax, ay - 6); cctx.lineTo(ax, ay + 6); cctx.closePath(); cctx.fill();
      }
      // scan confidence ticks for unidentified
      if (!t.identified) { cctx.strokeStyle = "rgba(0,216,255,0.6)"; cctx.setLineDash([4, 6]); cctx.lineDashOffset = -now / 40; cctx.strokeRect(x, y, w, h); cctx.setLineDash([]); }
    }
  }
  window.hud = window.hud || {};
  window.hud.frame = (b64, w, h, mirrored, tracks) => {
    camImg.src = "data:image/jpeg;base64," + b64;
    camW = w; camH = h; camMirror = mirrored; camTracks = tracks || []; lastFrameAt = performance.now();
    renderTracks();
  };
  function renderTracks() {
    const el = $("tracks"); el.innerHTML = "";
    for (const t of camTracks) {
      const d = document.createElement("span");
      d.className = "track " + (t.known ? "known" : t.identified ? "unknown" : "");
      d.innerHTML = `<b></b><small></small>`;
      d.querySelector("b").textContent = t.label;
      d.querySelector("small").textContent = (t.motion || "").toUpperCase() + (t.known ? ` · ${Math.round(t.score * 100)}%` : "") + (t.pose && t.pose !== "unknown" ? ` · ${t.pose.toUpperCase()}` : "") + (t.look && t.look !== "unknown" ? ` · ${t.look.toUpperCase()}` : "");
      el.appendChild(d);
    }
    $("vision-status").textContent = camTracks.length ? `${camTracks.length} IN VIEW` : present ? "PRESENT · WATCHING" : "WATCHING";
    const pill = $("people-pill");
    const known = camTracks.filter((t) => t.known).map((t) => t.name);
    if (known.length) { pill.textContent = known.join(" · "); pill.classList.remove("hidden"); } else pill.classList.add("hidden");
  }

  // ---------------------------------------------------------------- gauges
  function gauge(id, value, min, max, colour) {
    const c = $(id), g = c.getContext("2d"), W = c.width, H = c.height, R = W / 2 - 8;
    g.clearRect(0, 0, W, H); g.lineCap = "round";
    const a0 = Math.PI * 0.75, a1 = Math.PI * 2.25;
    g.strokeStyle = "rgba(0,216,255,0.12)"; g.lineWidth = 7; g.beginPath(); g.arc(W / 2, H / 2, R, a0, a1); g.stroke();
    if (value == null || isNaN(value)) return;
    const f = Math.max(0, Math.min(1, (value - min) / (max - min)));
    g.strokeStyle = colour; g.shadowColor = colour; g.shadowBlur = 10; g.beginPath(); g.arc(W / 2, H / 2, R, a0, a0 + (a1 - a0) * f); g.stroke(); g.shadowBlur = 0;
    for (let i = 0; i <= 10; i++) { const a = a0 + (a1 - a0) * i / 10; g.strokeStyle = "rgba(0,216,255,0.35)"; g.lineWidth = 1.5; g.beginPath(); g.moveTo(W / 2 + Math.cos(a) * (R - 10), H / 2 + Math.sin(a) * (R - 10)); g.lineTo(W / 2 + Math.cos(a) * (R - 14), H / 2 + Math.sin(a) * (R - 14)); g.stroke(); }
  }
  // Room sensors under the forecast: temperature, humidity, light level, motion (from the Smart Life sensors).
  function renderEnv() {
    const on = (list) => list.filter((d) => d.online);
    const climate = on(devices).find((d) => d.temperature != null || d.humidity != null || d.lux != null);
    const pirs = on(devices).filter((d) => d.motion != null);
    const set = (id, value, unit, word, colour) => {
      const el = $(id), b = el.querySelector("b");
      el.className = "rs" + (value == null ? " off" : "") + (colour === "motion" ? " motion" : "");
      if (colour && colour !== "motion") el.style.setProperty("--c", colour); else el.style.removeProperty("--c");
      b.innerHTML = value == null ? "--" : `${value}<small>${unit}</small>`;
      el.querySelector("em").textContent = word || "";
    };
    const t = climate?.temperature;
    set("rs-temp", t == null ? null : Number(t).toFixed(1), "°C", t == null ? "" : t >= 28 ? "HOT" : t >= 24 ? "WARM" : t >= 18 ? "COMFY" : t >= 14 ? "COOL" : "COLD",
        t == null ? null : t >= 28 ? "#ff6b5a" : t >= 24 ? "#ffb020" : t >= 18 ? "#3dffb8" : "#5ab8ff");
    const h = climate?.humidity;
    set("rs-hum", h, "%", h == null ? "" : h < 30 ? "DRY" : h <= 60 ? "COMFY" : "HUMID", h == null ? null : h < 30 ? "#ffb020" : h <= 60 ? "#00d8ff" : "#7b8cff");
    const l = climate?.lux;
    set("rs-lux", l, "lx", l == null ? "" : l < 10 ? "DARK" : l < 100 ? "DIM" : l < 500 ? "SOFT" : "BRIGHT", l == null ? null : l < 10 ? "#6c7cff" : l < 100 ? "#b98cff" : "#ffd25a");
    const moving = pirs.some((d) => d.motion);
    set("rs-pir", pirs.length ? (moving ? "Motion" : "Clear") : null, "", pirs.length ? (moving ? "NOW" : `${pirs.length} SENSOR${pirs.length > 1 ? "S" : ""}`) : "", moving ? "motion" : pirs.length ? "#00d8ff" : null);
  }                                        // the environment gauges were replaced by calendar + mail

  // ---------------------------------------------------------------- calendar month + inbox panel
  const note = (box, text, button, onTap) => { box.innerHTML = '<div class="empty"></div>'; const e = box.firstChild; e.textContent = text; if (button) { const b = document.createElement("button"); b.className = "link"; b.textContent = button; b.addEventListener("click", onTap); e.appendChild(b); } };
  let agendaData = null, calSel = null;                        // calSel: a day of this month the user tapped, or null = "coming up"
  const sameDay = (a, b) => a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate();
  function agRow(ev, now, showDay) {
    // a date badge (weekday over day number) on the left, the event and its time on the right
    const d = new Date(ev.ms), tomorrow = new Date(now.getTime() + 864e5);
    const wd = sameDay(d, now) ? "TODAY" : sameDay(d, tomorrow) ? "TMRW" : d.toLocaleDateString("en-GB", { weekday: "short" }).toUpperCase();
    const time = ev.allDay ? "All day" : `${pad(d.getHours())}:${pad(d.getMinutes())}`;
    const el = document.createElement("div"); el.className = "ag" + (sameDay(d, now) ? " now" : "") + (showDay ? "" : " noday");
    el.innerHTML = '<div class="ag-date"><small></small><b></b></div><div class="ag-main"><b></b><span></span></div>';
    el.querySelector(".ag-date small").textContent = wd; el.querySelector(".ag-date b").textContent = d.getDate();
    el.querySelector(".ag-main b").textContent = ev.title;
    el.querySelector(".ag-main span").textContent = time + (ev.location ? " · " + ev.location : "");
    return el;
  }
  function renderAgenda(e) {
    if (e) agendaData = e; e = agendaData; if (!e) return;
    const grid = $("cal-grid"), box = $("agenda"), now = new Date();
    $("cal-month").textContent = now.toLocaleDateString("en-GB", { month: "long", year: "numeric" }).toUpperCase(); $("cal-count").textContent = "";
    // month grid, Monday first
    const month = e.allowed && !e.hidden ? e.month || [] : [];
    const busy = new Set(month.map((ev) => new Date(ev.ms).getDate()));
    const first = new Date(now.getFullYear(), now.getMonth(), 1), days = new Date(now.getFullYear(), now.getMonth() + 1, 0).getDate(), lead = (first.getDay() + 6) % 7;
    let html = ["M", "T", "W", "T", "F", "S", "S"].map((w, i) => `<div class="wd${i >= 5 ? " we" : ""}">${w}</div>`).join("");
    for (let i = 0; i < lead; i++) html += '<div class="d out"></div>';
    for (let d = 1; d <= days; d++) html += `<div class="d${d === now.getDate() ? " now" : ""}${busy.has(d) ? " has" : ""}${d === calSel ? " sel" : ""}${(lead + d - 1) % 7 >= 5 ? " we" : ""}" data-d="${d}"><span>${d}</span></div>`;
    grid.innerHTML = html;
    grid.querySelectorAll(".d[data-d]").forEach((c) => c.addEventListener("click", () => { const d = Number(c.dataset.d); calSel = calSel === d ? null : d; renderAgenda(); }));
    // list under it: the tapped day, else what is coming up
    if (e.hidden) return note(box, "Hidden while you're away.");
    if (!e.allowed) return note(box, "Calendar access is off.", "ALLOW", () => native.allowCalendar());
    const list = calSel ? month.filter((ev) => new Date(ev.ms).getDate() === calSel) : (e.events || []);
    if (!list.length) return note(box, calSel ? `Nothing on the ${calSel}${["th", "st", "nd", "rd"][calSel % 10 > 3 || (calSel > 10 && calSel < 14) ? 0 : calSel % 10]}.` : "Nothing in the next 7 days.");
    box.innerHTML = "";
    list.slice(0, 3).forEach((ev) => box.appendChild(agRow(ev, now, !calSel)));   // three fit the panel; tap a day for that day
    $("cal-count").textContent = calSel ? `${list.length} ON ${calSel}` : `${(e.events || []).length} THIS WEEK`;
  }
  function renderMail(e) {
    const box = $("mails"), now = new Date(); $("mail-count").textContent = "";
    if (e.hidden) return note(box, "Hidden while you're away.");
    const stamp = (t) => { const d = new Date(t); return sameDay(d, now) ? `${pad(d.getHours())}:${pad(d.getMinutes())}` : d.toLocaleDateString("en-GB", { day: "numeric", month: "short" }); };
    const rows = (list) => { box.innerHTML = ""; list.slice(0, 6).forEach((m) => { const el = document.createElement("div"); el.className = "ml" + (m.unread ? " unread" : ""); el.innerHTML = "<b></b><time></time><span></span>"; el.querySelector("b").textContent = m.from || m.app || "(unknown)"; el.querySelector("time").textContent = stamp(m.t); el.querySelector("span").textContent = m.subject || ""; box.appendChild(el); }); };
    if (e.inbox) { if (!e.inbox.length) return note(box, "The inbox is empty."); rows(e.inbox); const u = e.inbox.filter((m) => m.unread).length; $("mail-count").textContent = u ? `${u} UNREAD` : ""; return; }
    if (e.inboxError) return note(box, "Could not read the inbox: " + e.inboxError + ".", "RETRY", () => native.refreshMail());
    if (e.configured) return note(box, "Reading the inbox…");
    // no mailbox access yet: show the tablet's own mail notifications, and say how to get the full inbox
    if (e.enabled && (e.list || []).length) { rows(e.list.map((m) => ({ ...m, unread: true }))); $("mail-count").textContent = `${e.list.length} NEW`; return; }
    note(box, "To list your inbox here, add your Gmail address and app password under Settings > KEYS." + (e.enabled ? "" : " New-mail notifications are off too."), e.enabled ? null : "TURN ON", () => native.allowMail());
  }
  $("btn-mail-refresh").addEventListener("click", () => { toast("Refreshing…"); native.refreshMail(); });

  // ---------------------------------------------------------------- weather
  const WX_ICON = (code, h) => {
    const night = h != null && (h < 6 || h >= 19);
    if ([113].includes(code)) return night ? "🌙" : "☀️";
    if ([116].includes(code)) return night ? "☁️" : "⛅";
    if ([119, 122, 143, 248, 260].includes(code)) return "☁️";
    if ([176, 263, 266, 293, 296, 299, 302, 305, 308, 353, 356, 359].includes(code)) return "🌧️";
    if ([179, 182, 185, 227, 230, 281, 284, 311, 314, 317, 320, 323, 326, 329, 332, 335, 338, 350, 362, 365, 368, 371, 374, 377].includes(code)) return "🌨️";
    if ([200, 386, 389, 392, 395].includes(code)) return "⛈️";
    return "🌤️";
  };
  function renderWeather(w) {
    weather = w;
    $("wx-temp").textContent = w.temp; $("wx-desc").textContent = w.desc + (w.place ? " · " + w.place : "");
    $("wx-sub").textContent = `FEELS ${w.feels}° · ☀ ${w.sunrise} · ☾ ${w.sunset}`;
    const fc = $("forecast"); fc.innerHTML = "";
    const h = new Date().getHours();
    const hours = (w.hours || []).filter((x) => x.h + 3 > h);
    for (const x of hours.slice(0, 5)) {
      const d = document.createElement("div"); d.className = "fc" + (x.h <= h && h < x.h + 3 ? " now" : "");
      d.innerHTML = `<span class="muted">${x.h <= h && h < x.h + 3 ? "NOW" : String(x.h).padStart(2, "0") + ":00"}</span><span class="ico">${WX_ICON(x.code, x.h)}</span><b>${x.t}°</b><span class="rain">${x.rain >= 20 ? "☂ " + x.rain + "%" : "&nbsp;"}</span>`;
      fc.appendChild(d);
    }
    for (const day of (w.days || []).slice(1, 3)) {
      const d = document.createElement("div"); d.className = "fc";
      const name = new Date(day.date + "T12:00").toLocaleDateString("en-GB", { weekday: "short" }).toUpperCase();
      d.innerHTML = `<span class="muted">${name}</span><span class="ico">${WX_ICON(0)}</span><b>${day.max}°</b><span class="muted">${day.min}°</span>`;
      fc.appendChild(d);
    }
    renderEnv();
  }

  // ---------------------------------------------------------------- clock
  const pad = (n) => String(n).padStart(2, "0");
  // Open conversation: the native side keeps the microphone open until this time (ms), 0 = closed.
  let convUntil = 0;
  // "Stand by": she isn't listening for her name until she is tapped (the chip says so, in amber)
  let standby = false;
  const wakeChipText = () => (standby ? "STAND BY · TAP ME" : "HEY SOFIA");
  function renderConv() {
    const left = convUntil - Date.now(), chip = $("chip-wake");
    if (left > 0) {
      $("chip-wake-text").textContent = `OPEN MIC ${Math.floor(left / 60000)}:${pad(Math.floor(left / 1000) % 60)}`;
      chip.classList.add("live");
    } else if (chip.classList.contains("live")) { $("chip-wake-text").textContent = wakeChipText(); chip.classList.remove("live"); }
  }
  function clock() {
    const d = new Date();
    renderConv();
    if (usage && usageDay !== dayKey(d)) renderUsage();        // midnight: today starts from zero
    $("clock").textContent = `${pad(d.getHours())}:${pad(d.getMinutes())}`; $("seconds").textContent = `:${pad(d.getSeconds())}`;
    $("dim-clock").textContent = `${pad(d.getHours())}:${pad(d.getMinutes())}`;
    $("date").textContent = d.toLocaleDateString("en-GB", { weekday: "long", day: "numeric", month: "long" });
    const h = d.getHours();
    $("greeting").textContent = h < 5 ? "Burning the midnight oil" : h < 12 ? "Good morning" : h < 17 ? "Good afternoon" : h < 22 ? "Good evening" : "Working late tonight";
    if (focusEndsAt) { const s = Math.max(0, Math.round((focusEndsAt - Date.now()) / 1000)); $("focus-label").textContent = `${pad(Math.floor(s / 60))}:${pad(s % 60)}`; }
  }

  // ---------------------------------------------------------------- chat + toast + events
  function addMsg(who, text) {
    const chat = $("chat"); if (partialEl) { partialEl.remove(); partialEl = null; }
    const el = document.createElement("div"); el.className = `msg ${who}`; el.textContent = text; chat.appendChild(el);
    while (chat.children.length > 60) chat.firstChild.remove();
    chat.scrollTop = chat.scrollHeight; return el;
  }
  let toastTimer = 0;
  function toast(text) { const t = $("toast"); t.textContent = text; t.classList.remove("hidden"); clearTimeout(toastTimer); toastTimer = setTimeout(() => t.classList.add("hidden"), 3500); }
  function addEvent(e, prepend = true) {
    const list = $("events"), el = document.createElement("div"); el.className = "ev k-" + e.kind;          // prefixed: a kind like "vision" must not pick up page styles
    const d = new Date(e.t);
    el.innerHTML = `<time>${pad(d.getHours())}:${pad(d.getMinutes())}</time><i></i><span></span>`; el.querySelector("span").textContent = e.text;
    if (prepend) list.prepend(el); else list.appendChild(el);
    while (list.children.length > 40) list.lastChild.remove();
  }

  // ---------------------------------------------------------------- devices
  const ICONS = {
    light: '<svg viewBox="0 0 24 24"><path d="M9 21h6v-1H9v1Zm3-19a7 7 0 0 0-4 12.7V17a1 1 0 0 0 1 1h6a1 1 0 0 0 1-1v-2.3A7 7 0 0 0 12 2Z"/></svg>',
    plug: '<svg viewBox="0 0 24 24"><path d="M16 7V3h-2v4h-4V3H8v4H7a1 1 0 0 0-1 1v4a6 6 0 0 0 5 5.9V22h2v-4.1a6 6 0 0 0 5-5.9V8a1 1 0 0 0-1-1h-1Z"/></svg>',
    switch: '<svg viewBox="0 0 24 24"><path d="M17 7H7a5 5 0 0 0 0 10h10a5 5 0 0 0 0-10Zm0 8a3 3 0 1 1 0-6 3 3 0 0 1 0 6Z"/></svg>',
    motion: '<svg viewBox="0 0 24 24"><path d="M13.5 5.5a2 2 0 1 0 0-4 2 2 0 0 0 0 4ZM9.8 8.9 7 23h2.1l1.8-8 2.1 2v6h2v-7.5l-2.1-2 .6-3A7.3 7.3 0 0 0 19 13v-2a5 5 0 0 1-4.4-2.5l-1-1.6a2 2 0 0 0-2.6-.7L6 8.3V13h2V9.6l1.8-.7"/></svg>',
    climate: '<svg viewBox="0 0 24 24"><path d="M15 13V5a3 3 0 0 0-6 0v8a5 5 0 1 0 6 0Zm-3 7a3 3 0 0 1-1.7-5.5l.7-.5V5a1 1 0 0 1 2 0v9l.7.5A3 3 0 0 1 12 20Z"/></svg>',
    fan: '<svg viewBox="0 0 24 24"><path d="M12 11a1 1 0 1 0 0 2 1 1 0 0 0 0-2Zm.5-9C17 2 17.1 9 14 10.3 13.3 9 13 8 13 7c0-2 1.5-3.3-.5-5Zm8.3 13.8c-2.3 3.9-8.4.5-8-2.9 1.5.1 2.5.4 3.4.9 1.7 1 2.1 3 4.6 2ZM3.2 16.2c-2.2-4 3.8-7.5 6.4-5.4-.8 1.3-1.5 2-2.4 2.5-1.7 1-3.6.4-4 2.9Z"/></svg>',
    device: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="6"/></svg>',
  };
  function renderDevices(list) {
    devices = list;
    const tiles = $("tiles"); tiles.innerHTML = "";
    if (!list.length) tiles.innerHTML = '<div class="empty">Link Smart Life in settings to see your devices.</div>';
    let power = 0;
    for (const d of list) {
      const el = document.createElement("button"), sensor = !d.switchable;
      el.className = "tile" + (d.noPower ? " nopower" : "") + (d.viaWifi ? " wifi" : "") + (d.parentId ? " gang" : "") + (sensor && d.online && (d.humidity != null || d.lux != null) ? " readings" : "") + (d.on ? " on" : "") + (d.online ? "" : " offline") + (sensor ? " sensor" : "") + (d.motion ? " motion-on" : "");
      const state = d.noPower ? "NO POWER" : !d.online ? "OFFLINE" : sensor ? (d.motion != null ? (d.motion ? "MOTION" : "CLEAR") : "SENSOR") : d.on ? "ON" : "OFF";
      const details = [];
      if (d.temperature != null) details.push(`${Number(d.temperature).toFixed(1)}°C`);
      if (d.humidity != null) details.push(`${d.humidity}% RH`);
      if (d.lux != null) details.push(`☀ ${d.lux} lx`);
      if (d.timerSec) details.push(`⏱ ${Math.ceil(d.timerSec / 60)} min`);
      if (d.on && d.brightness != null) details.push(`${d.brightness}%`);
      if (d.on && d.powerW != null) { details.push(`${d.powerW.toFixed(d.powerW < 10 ? 1 : 0)} W`); power += d.powerW; }
      if (d.battery != null) details.push(`🔋${d.battery}%`);
      el.innerHTML = `<div class="row">${ICONS[d.kind] || ICONS.device}<div><div class="name"></div><div class="state">${state}</div></div></div><div class="detail">${details.join(" · ") || "&nbsp;"}</div>`;
      el.querySelector(".name").textContent = d.name;
      if (d.on && d.brightness != null) { const bar = document.createElement("i"); bar.className = "bar"; bar.style.width = d.brightness + "%"; el.appendChild(bar); }
      if (d.colour && d.on) { const dot = document.createElement("i"); dot.className = "dot"; dot.style.background = d.colour; dot.style.boxShadow = `0 0 8px ${d.colour}`; el.appendChild(dot); }
      if (d.online && !sensor) {
        let timer = 0;
        el.addEventListener("pointerdown", () => { timer = setTimeout(() => { timer = 0; openDevice(d); }, 500); });
        el.addEventListener("pointerup", () => { if (timer) { clearTimeout(timer); timer = 0; el.classList.add("busy"); native.toggleDevice(d.id); } });
        el.addEventListener("pointerleave", () => { if (timer) { clearTimeout(timer); timer = 0; } });
      }
      tiles.appendChild(el);
    }
    $("dev-count").textContent = list.filter((d) => d.online).length;
    $("dev-power").textContent = `${power.toFixed(power < 10 ? 1 : 0)} W`;
    renderEnv();
  }

  // device sheet (long-press)
  let sheetDevice = null;
  let musicSync = true, followScale = 100, musicBright = 100;
  /** Light strips: Sofia's own effects (follow me, running light, music sync), with the running one highlighted. */
  function renderEffects(d) {
    const box = $("ds-fx"); box.innerHTML = "";
    $("ds-fx-row").classList.toggle("hidden", !d.strip && !d.musicCapable);
    const add = (label, effect, on) => {
      const b = document.createElement("button"); b.textContent = label; b.className = on ? "on" : "";
      b.addEventListener("click", () => { native.stripEffect(d.id, effect); box.querySelectorAll("button").forEach((x) => x.classList.remove("on")); if (!["stop", "music_off", "area_up", "area_down", "music_up", "music_down"].includes(effect)) b.classList.add("on"); });
      box.appendChild(b);
    };
    if (d.strip) {
      add("Follow me", "follow", d.effect === "follow");
      add("Run ←", "run_rl", false); add("Run →", "run_lr", false); add("Bounce", "bounce", false); add("Rainbow run", "rainbow", false);
      add("Stop", "stop", false);
      add("Area −", "area_down", false); add(`Area + · ${followScale}%`, "area_up", false);
    }
    if (d.musicCapable) {
      add(musicSync ? "Music sync: ON" : "Music sync: OFF", musicSync ? "music_off" : "music_on", musicSync);
      add("Music light −", "music_down", false); add(`Music light + · ${musicBright}%`, "music_up", false);
    }
  }

  function openDevice(d) {
    sheetDevice = d;
    $("ds-name").textContent = d.name;
    const rows = [["STATE", d.on ? "ON" : "OFF"], ["TYPE", d.kind.toUpperCase()]];
    if (d.brightness != null) rows.push(["BRIGHTNESS", d.brightness + "%"]);
    if (d.powerW != null) rows.push(["POWER", d.powerW.toFixed(1) + " W"]);
    if (d.workMode) rows.push(["MODE", d.workMode.toUpperCase()]);
    if (d.voltage != null) rows.push(["VOLTAGE", d.voltage.toFixed(1) + " V"]);
    if (d.currentMa != null) rows.push(["CURRENT", (d.currentMa / 1000).toFixed(2) + " A"]);
    if (d.temperature != null) rows.push(["TEMPERATURE", Number(d.temperature).toFixed(1) + " °C"]);
    if (d.humidity != null) rows.push(["HUMIDITY", d.humidity + " %"]);
    if (d.lux != null) rows.push(["LIGHT", d.lux + " lux"]);
    if (d.pirDelay) rows.push(["MOTION HOLD", d.pirDelay]);
    if (d.timerSec) rows.push(["TIMER", Math.ceil(d.timerSec / 60) + " min left"]);
    if (d.battery != null) rows.push(["BATTERY", d.battery + "%"]);
    $("ds-grid").innerHTML = rows.map(([k, v]) => `<span>${k}</span><b>${v}</b>`).join("");
    $("ds-dim-row").classList.toggle("hidden", !d.dimmable);
    $("ds-dim").value = d.brightness ?? 50; $("ds-dim-v").textContent = ($("ds-dim").value) + "%";
    // white warmth, modes, timer
    $("ds-warm-row").classList.toggle("hidden", d.colourTemp == null);
    if (d.colourTemp != null) $("ds-warm").value = d.colourTemp;
    const modes = d.modes || [];
    $("ds-mode-row").classList.toggle("hidden", modes.length < 2);
    $("ds-modes").innerHTML = "";
    modes.forEach((m) => { const b = document.createElement("button"); b.textContent = m[0].toUpperCase() + m.slice(1); b.className = d.workMode === m ? "on" : ""; b.addEventListener("click", () => { native.deviceExtra(d.id, "set_light_mode", m); $("ds-modes").querySelectorAll("button").forEach((x) => x.classList.toggle("on", x === b)); }); $("ds-modes").appendChild(b); });
    $("ds-timer-row").classList.toggle("hidden", !d.switchable);
    $("ds-timer-v").textContent = d.timerSec ? `· ${Math.ceil(d.timerSec / 60)} min left` : "";
    $("ds-timers").innerHTML = "";
    [[15, "15 min"], [30, "30 min"], [60, "1 hour"], [120, "2 hours"], [0, "Cancel"]].forEach(([m, label]) => {
      const b = document.createElement("button"); b.textContent = (m && d.on ? "Off in " : m ? "On in " : "") + label;
      b.addEventListener("click", () => native.deviceExtra(d.id, "set_device_timer", String(m))); $("ds-timers").appendChild(b);
    });
    // the device's own settings (power-on state, child lock, indicator light...)
    $("ds-opts").innerHTML = "";
    (d.options || []).forEach((o) => {
      const row = document.createElement("div"); row.className = "ds-opt";
      row.innerHTML = "<label></label><div class='chips-row'></div>"; row.querySelector("label").textContent = o.label;
      const box = row.querySelector("div");
      const choices = o.choices.length ? o.choices : [{ value: true, label: "On" }, { value: false, label: "Off" }];
      choices.forEach((c) => { const b = document.createElement("button"); b.textContent = c.label; b.className = String(o.value) === String(c.value) ? "on" : "";
        b.addEventListener("click", () => { native.deviceOption(d.id, o.code, JSON.stringify(c.value)); box.querySelectorAll("button").forEach((x) => x.classList.toggle("on", x === b)); }); box.appendChild(b); });
      $("ds-opts").appendChild(row);
    });
    $("ds-opts-row").classList.toggle("hidden", !(d.options || []).length);
    $("ds-src").textContent = d.noPower ? "No power: the device has gone from the Wi-Fi (wall switch off?)" : d.viaWifi ? "Live from the device over your Wi-Fi" : "From the Tuya cloud";
    const rgb = d.kind === "light" && (d.colour != null || d.category === "dd" || (d.modes || []).includes("colour"));
    $("ds-colour-row").classList.toggle("hidden", !rgb);
    const sw = $("swatches"); sw.innerHTML = "";
    [[0, 100, "Red"], [30, 100, "Orange"], [45, 60, "Warm"], [120, 100, "Green"], [180, 100, "Cyan"], [220, 100, "Blue"], [275, 100, "Purple"], [300, 100, "Pink"], [0, 0, "White"]]
      .forEach(([h, s, n]) => { const b = document.createElement("button"); b.className = "swatch"; b.title = n; b.style.background = `hsl(${h} ${s}% ${s ? 50 : 100}%)`; b.addEventListener("click", () => native.setColour(d.id, h, s, 100)); sw.appendChild(b); });   // Sofia sends it to a running effect if there is one
    renderEffects(d);
    $("device-sheet").classList.remove("hidden");
  }
  $("ds-warm").addEventListener("change", (e) => { if (sheetDevice) native.deviceExtra(sheetDevice.id, "set_white_warmth", e.target.value); });
  $("ds-dim").addEventListener("input", (e) => { $("ds-dim-v").textContent = e.target.value + "%"; });
  $("ds-dim").addEventListener("change", (e) => { if (sheetDevice) native.setBrightness(sheetDevice.id, Number(e.target.value)); });
  $("ds-toggle").addEventListener("click", () => { if (sheetDevice) native.toggleDevice(sheetDevice.id); $("device-sheet").classList.add("hidden"); });
  $("ds-close").addEventListener("click", () => $("device-sheet").classList.add("hidden"));

  // ---------------------------------------------------------------- AI usage monitor
  // e.history: { "yyyy-mm-dd": [tokensIn, tokensOut, calls] } kept by the app for the last two months.
  let usage = null, usageDay = "";
  const dayKey = (d) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
  const kTok = (n) => (n >= 1e6 ? (n / 1e6).toFixed(2) + "M" : n >= 1000 ? (n / 1000).toFixed(n >= 10000 ? 0 : 1) + "k" : String(n));
  function renderUsage() {
    const e = usage; if (!e) return;
    const usd = (x) => "$" + (x || 0).toFixed(2);
    const hist = e.history || {}, now = new Date();
    usageDay = dayKey(now);
    // cost is stored per day at the price of the model that answered; older entries are priced at the current model
    const day = (key) => { const v = hist[key] || [0, 0, 0, 0]; return { key, in: v[0] || 0, out: v[1] || 0, calls: v[2] || 0, cost: v[3] != null ? v[3] : ((v[0] || 0) * (e.priceIn || 0) + (v[1] || 0) * (e.priceOut || 0)) / 1e6 }; };
    const days = []; for (let i = 13; i >= 0; i--) { const d = new Date(now); d.setDate(d.getDate() - i); days.push(day(dayKey(d))); }
    const t = days[13], calls = (n) => `${n} call${n === 1 ? "" : "s"}`;
    $("ub-model").textContent = (e.model || "no AI").replace("claude-", "").toUpperCase();
    $("ub-today").textContent = kTok(t.in + t.out); $("ub-today-split").textContent = `${kTok(t.in)} in · ${kTok(t.out)} out`;
    $("ub-today-cost").textContent = usd(t.cost); $("ub-today-calls").textContent = t.calls ? calls(t.calls) : "";
    $("ub-last").textContent = e.lastIn ? kTok(e.lastIn + e.lastOut) : "—";
    $("ub-last-sub").textContent = e.lastIn ? `${kTok(e.lastIn)} in · ${kTok(e.lastOut)} out · ${usd(e.lastCost)}` : "no reply yet";
    $("ub-session").textContent = kTok((e.sessionIn || 0) + (e.sessionOut || 0));
    $("ub-session-sub").textContent = `${calls(e.calls || 0)} · ${usd(e.sessionCost)}`;
    let mTok = 0, mCost = 0;
    Object.keys(hist).forEach((key) => { if (key.startsWith(usageDay.slice(0, 7))) { const d = day(key); mTok += d.in + d.out; mCost += d.cost; } });
    $("ub-month").textContent = usd(mCost); $("ub-month-sub").textContent = `${kTok(mTok)} tokens`;
    const week = days.slice(7), max = Math.max(1, ...week.map((d) => d.in + d.out));
    $("ub-bars").innerHTML = week.map((d, i) => `<i class="${i === 6 ? "today" : ""}" style="height:${Math.max(6, Math.round(((d.in + d.out) / max) * 100))}%"></i>`).join("");
    $("us-rows").innerHTML = days.slice().reverse().map((d) => `<tr><td>${d.key === usageDay ? "Today" : new Date(d.key + "T12:00").toLocaleDateString("en-GB", { weekday: "short", day: "numeric", month: "short" })}</td><td>${d.calls || (d.in ? "—" : 0)}</td><td>${kTok(d.in)}</td><td>${kTok(d.out)}</td><td>${usd(d.cost)}</td></tr>`).join("");
    $("us-note").textContent = e.priceIn || e.priceOut
      ? `Estimate. Now using ${e.model} at $${e.priceIn} per million input tokens and $${e.priceOut} per million output tokens; each day is priced with the model that answered. The provider's own console has the exact bill.`
      : `No price is set for ${e.model || "this model"}, so its cost shows as $0. Add its prices under Settings > AI to see an estimate.`;
  }
  // The native player / browser panel is laid over the chat column: report where that is (device pixels).
  // While music / video plays the player is docked small at the bottom of the chat, with the spectrum just above it,
  // and the chat keeps its upper part (padded so the newest message stays above them).
  // ---- quick AI picker: the "AI · AUTO" chip in the top bar
  function showAiMode(st) {
    try { st = st || (native.localAiStatus ? JSON.parse(native.localAiStatus()) : null); } catch (e) { st = null; }
    if (!st) return;
    const mode = st.mode || "small";
    $("ai-mode").textContent = { small: "AUTO", off: "ONLINE", all: "TAB ONLY" }[mode] || "AUTO";
    document.querySelectorAll("#ai-menu button").forEach(b => b.classList.toggle("on", b.dataset.m === mode));
    const tabReady = st.state === "ready" || st.state === "loading";
    document.querySelectorAll('#ai-menu button[data-m="small"], #ai-menu button[data-m="all"]').forEach(b => b.disabled = !tabReady && b.dataset.m !== mode);
  }
  $("chip-ai").addEventListener("click", ev => {
    ev.stopPropagation();
    const m = $("ai-menu"), r = $("chip-ai").getBoundingClientRect();
    showAiMode();
    m.style.left = Math.max(8, Math.min(r.left, innerWidth - 396)) + "px"; m.style.top = (r.bottom + 8) + "px";
    m.classList.toggle("hidden");
  });
  $("ai-menu").addEventListener("click", ev => {
    ev.stopPropagation();
    const b = ev.target.closest("button[data-m]");
    if (!b || b.disabled) return;
    if (native.setAiMode) native.setAiMode(b.dataset.m);
    $("ai-menu").classList.add("hidden");
  });
  document.addEventListener("click", () => $("ai-menu").classList.add("hidden"));
  setTimeout(showAiMode, 500);

  // ---- on-device AI card in Settings > AI brain
  function showLocalAi(st) {
    try { st = st || (native.localAiStatus ? JSON.parse(native.localAiStatus()) : null); } catch (e) { st = null; }
    if (!st) return;
    const btn = $("btn-local"), bar = $("local-bar"), note = $("local-note"), badge = $("st-local");
    $("local-name").textContent = st.name || "On-device model";
    bar.classList.toggle("hidden", st.state !== "downloading");
    $("local-fill").style.width = (st.progress || 0) + "%";
    const map = {
      none: ["DOWNLOAD", `Downloads once (about ${st.size}) from Google's LiteRT model collection on Hugging Face.`, ""],
      downloading: ["STOP", `Downloading… ${st.progress || 0}% of ${st.size}. Sofia keeps working meanwhile.`, "DOWNLOADING"],
      loading: ["DELETE", "Loading into memory…", "LOADING"],
      ready: ["DELETE", `On the Tab (${st.size}). Answers small questions without the internet.`, "READY"],
      error: ["DOWNLOAD", `Problem: ${st.error || "unknown"}. Tap DOWNLOAD to try again (it resumes).`, "ERROR"],
    }[st.state] || ["DOWNLOAD", "", ""];
    btn.textContent = map[0]; note.textContent = map[1]; badge.textContent = map[2];
    badge.className = "state" + (st.state === "ready" ? " ok" : "");
    btn.dataset.state = st.state;
  }
  $("btn-local").addEventListener("click", () => {
    const s = $("btn-local").dataset.state;
    if (s === "downloading") native.localAiStop && native.localAiStop();
    else if (s === "ready" || s === "loading") { if (confirm("Delete the on-device AI model from the Tab? You can download it again later.")) native.localAiDelete && native.localAiDelete(); }
    else native.localAiDownload && native.localAiDownload();
  });

  // The map / web page panel (info) covers the chat; the player then shrinks to a small corner window on top of it.
  let playerMedia = false, infoOpen = false;
  const SPEC_H = 76, GAP = 8;
  function reportPanelRect() {
    const chat = $("chat"), k = window.devicePixelRatio || 1;
    chat.style.paddingBottom = "";
    const r = chat.getBoundingClientRect();
    if (!native.panelRect || r.width <= 50) return;
    const px = (x, y, w, h) => [Math.round(x * k), Math.round(y * k), Math.round(w * k), Math.round(h * k)];
    native.panelRect(...px(r.left, r.top, r.width, r.height));                 // the info panel always takes the whole chat area
    window.__spectrumRect = null;
    if (!playerMedia || !native.playerRect) return;
    if (infoOpen) {                                                             // mini player in the bottom-right corner
      const w = Math.round(Math.min(320, r.width * 0.44)), h = Math.round(w * 9 / 16 + 36);
      native.playerRect(...px(r.right - w - 10, r.bottom - h - 10, w, h));
      return;
    }
    const ph = Math.round(Math.min(r.width * 9 / 16 + 36, r.height * 0.42));
    const top = r.bottom - ph;
    native.playerRect(...px(r.left, top, r.width, ph));
    window.__spectrumRect = { left: r.left + 6, top: top - SPEC_H - GAP, width: r.width - 12, height: SPEC_H };
    chat.style.paddingBottom = (ph + SPEC_H + GAP * 2) + "px";
    chat.scrollTop = chat.scrollHeight;
  }
  window.addEventListener("resize", reportPanelRect); setTimeout(reportPanelRect, 800); setTimeout(reportPanelRect, 4000);

  $("usagebar").addEventListener("click", () => $("usage-sheet").classList.remove("hidden"));
  $("us-close").addEventListener("click", () => $("usage-sheet").classList.add("hidden"));

  // ---------------------------------------------------------------- TAB status panel
  const tabHist = [];               // {t, clock, app, heat, ram, ping}, last 15 minutes
  let tabLast = null, hudFps = 0;
  (function fpsMeter() {             // the HUD's own frame rate, a cheap sign of the panel struggling
    let n = 0, t0 = performance.now();
    const loop = (t) => { n++; if (t - t0 >= 2000) { hudFps = Math.round(n * 1000 / (t - t0)); n = 0; t0 = t; } requestAnimationFrame(loop); };
    requestAnimationFrame(loop);
  })();
  const upText = (m) => m >= 1440 ? `${Math.floor(m / 1440)}d ${Math.floor(m % 1440 / 60)}h` : m >= 60 ? `${Math.floor(m / 60)}h ${m % 60}m` : `${m}m`;
  function tsSet(id, value, pct, sub, level) {
    const el = $(id); if (!el) return;
    el.querySelector("b").textContent = value;
    el.querySelector("i s").style.width = Math.max(0, Math.min(100, pct || 0)) + "%";
    el.querySelector("small").textContent = sub || "";
    el.classList.remove("warn", "bad", "good"); if (level) el.classList.add(level);
  }
  function showTabStats(s) {
    tabLast = s;
    const ramUsed = s.ramTotalMb ? 100 - s.ramFreeMb * 100 / s.ramTotalMb : 0;
    const clock = s.clock != null ? s.clock : s.appCpu;
    tsSet("ts-cpu", s.clock != null ? `${s.clock}%` : `${s.appCpu}%`, clock,
      `Sofia ${s.appCpu}%${s.ghz ? " · " + s.ghz + " GHz" : ""}`, clock > 85 ? "bad" : clock > 60 ? "warn" : "");
    tsSet("ts-ram", `${(s.ramFreeMb / 1024).toFixed(1)} GB`, ramUsed,
      `free of ${Math.round(s.ramTotalMb / 1024)} GB · Sofia ${(s.appMb / 1024).toFixed(1)} GB`, s.ramLow ? "bad" : ramUsed > 85 ? "warn" : "");
    tsSet("ts-bat", `${s.battery}%`, s.battery,
      s.full ? "full" : s.charging ? `charging${s.plugged ? " · " + s.plugged : ""}${s.watts ? " · " + s.watts + " W" : ""}` : `on battery${s.watts ? " · " + s.watts + " W" : ""}`,
      s.battery <= 15 && !s.charging ? "bad" : s.battery <= 30 && !s.charging ? "warn" : s.charging ? "good" : "");
    const hot = { cool: "", warm: "warn", hot: "bad", "very hot": "bad", critical: "bad" }[s.thermal] || "";
    tsSet("ts-heat", `${(+s.battTemp).toFixed(1)}°`, (s.battTemp - 20) * 100 / 25,
      `${s.thermal || "—"}${s.headroom != null ? " · " + s.headroom + "% of limit" : ""}`, hot || (s.battTemp >= 42 ? "bad" : s.battTemp >= 38 ? "warn" : ""));
    const diskUsed = s.diskTotalGb ? 100 - s.diskFreeGb * 100 / s.diskTotalGb : 0;
    tsSet("ts-disk", `${Math.round(s.diskFreeGb)} GB`, diskUsed, `free of ${Math.round(s.diskTotalGb)} GB`, s.diskFreeGb < 5 ? "bad" : s.diskFreeGb < 15 ? "warn" : "");
    const bars = s.rssi == null ? null : s.rssi >= -55 ? 4 : s.rssi >= -67 ? 3 : s.rssi >= -75 ? 2 : 1;
    tsSet("ts-net", s.net === "offline" ? "OFFLINE" : s.pingMs > 0 ? `${s.pingMs} ms` : s.net, bars ? bars * 25 : (s.pingOk ? 100 : 0),
      s.net === "offline" ? "no network" : `${s.net}${s.band ? " " + s.band : ""}${s.rssi != null ? " · " + s.rssi + " dBm" : ""}${!s.pingOk ? " · no internet" : ""}`,
      s.net === "offline" || !s.pingOk ? "bad" : (bars && bars <= 1) || s.pingMs > 400 ? "warn" : "");
    $("ts-sub").textContent = `UP ${upText(s.appUpMin)} · ${hudFps} FPS${s.camOn && s.camFps ? " · CAM " + s.camFps + "/s" : ""}`;
    tabHist.push({ t: Date.now(), clock, app: s.appCpu, heat: +s.battTemp, ram: s.ramFreeMb / 1024, ping: s.pingMs > 0 ? s.pingMs : null });
    while (tabHist.length && tabHist[0].t < Date.now() - 15 * 60000) tabHist.shift();
    if (!$("tab-sheet").classList.contains("hidden")) drawTabSheet();
  }
  function spark(id, series, colours, fixedMax) {
    const c = $(id); if (!c) return;
    const g = c.getContext("2d"), W = c.width, H = c.height; g.clearRect(0, 0, W, H);
    const all = series.flat().filter(v => v != null); if (!all.length) return;
    let lo = fixedMax != null ? 0 : Math.min(...all), hi = fixedMax != null ? fixedMax : Math.max(...all);
    if (hi - lo < 1e-6) { hi += 1; lo -= 1; } const pad = (hi - lo) * .12; if (fixedMax == null) { lo -= pad; hi += pad; }
    const t0 = Date.now() - 15 * 60000;
    series.forEach((vals, k) => {
      g.beginPath(); let started = false;
      vals.forEach((v, i) => { if (v == null) return; const x = (tabHist[i].t - t0) / (15 * 60000) * W, y = H - 6 - (v - lo) / (hi - lo) * (H - 12);
        if (!started) { g.moveTo(x, y); started = true; } else g.lineTo(x, y); });
      g.strokeStyle = colours[k]; g.lineWidth = 2.5; g.shadowColor = colours[k]; g.shadowBlur = 6; g.stroke();
    });
    g.shadowBlur = 0; g.fillStyle = "rgba(160,200,220,.55)"; g.font = "20px monospace";
    g.fillText(hi.toFixed(hi < 10 ? 1 : 0), 8, 22); g.fillText(lo.toFixed(lo < 10 ? 1 : 0), 8, H - 10);
  }
  function drawTabSheet() {
    const s = tabLast; if (!s) return;
    spark("tsd-cpu", [tabHist.map(h => h.clock), tabHist.map(h => h.app)], ["#00d8ff", "#3dffb8"], 100);
    spark("tsd-heat", [tabHist.map(h => h.heat)], ["#ffb020"]);
    spark("tsd-ram", [tabHist.map(h => h.ram)], ["#b98cff"]);
    spark("tsd-ping", [tabHist.map(h => h.ping)], ["#8aeeff"]);
    $("tsd-model").textContent = `${s.model || ""} · Android ${s.android || ""}`;
    const rows = [
      ["CPU clock", s.clock != null ? `${s.clock}% of top speed · fastest core ${s.ghz} GHz` : "not readable"],
      ["Sofia's CPU", `${s.appCpu}% of ${s.cores} cores`],
      ["Memory", `${(s.ramFreeMb / 1024).toFixed(1)} GB free of ${(s.ramTotalMb / 1024).toFixed(1)} GB${s.ramLow ? " · LOW" : ""}`],
      ["Sofia's memory", `${(s.appMb / 1024).toFixed(2)} GB`],
      ["Battery", `${s.battery}% · ${s.full ? "full" : s.charging ? "charging" : "discharging"}${s.plugged ? " · " + s.plugged : ""}${s.currentMa != null ? " · " + s.currentMa + " mA" : ""}${s.watts ? " · " + s.watts + " W" : ""}`],
      ["Battery health", s.health || "—"],
      ["Temperature", `${(+s.battTemp).toFixed(1)} °C · ${s.thermal || "—"}${s.headroom != null ? ` · ${s.headroom}% of throttle limit` : ""}`],
      ["Power saving", s.saver ? "on" : "off"],
      ["Storage", `${s.diskFreeGb.toFixed(1)} GB free of ${Math.round(s.diskTotalGb)} GB · AI model ${s.modelGb.toFixed(1)} GB`],
      ["Network", `${s.net}${s.band ? " · " + s.band : ""}${s.rssi != null ? " · " + s.rssi + " dBm" : ""}${s.linkMbps ? " · " + s.linkMbps + " Mbps link" : ""}`],
      ["Internet", s.pingOk ? (s.pingMs > 0 ? `${s.pingMs} ms round trip` : "checking…") : "not reachable"],
      ["HUD", `${hudFps} frames/s`],
      ["Camera", s.camOn ? `analysing ${s.camFps || "—"} frames/s` : "off"],
      ["Wake word", s.wakeOn ? "listening" : "off"],
      ["On-device AI", s.localAi],
      ["Uptime", `Sofia ${upText(s.appUpMin)} · Tab ${upText(s.tabUpMin)}`],
    ];
    $("tsd-grid").innerHTML = rows.map(([k, v]) => `<span>${k}</span><b>${v}</b>`).join("");
  }
  // hidden unless switched on from the pulse button by the battery reading in the top bar (remembered)
  function setTabPanel(on) {
    $("tabstat").classList.toggle("hidden", !on); $("tab-toggle").classList.toggle("on", on);
    try { localStorage.setItem("sofia.tabPanel", on ? "1" : "0"); } catch (e) {}
  }
  let tabPanelOn = false; try { tabPanelOn = localStorage.getItem("sofia.tabPanel") === "1"; } catch (e) {}
  setTabPanel(tabPanelOn);
  $("tab-toggle").addEventListener("click", () => setTabPanel($("tabstat").classList.contains("hidden")));
  $("tabstat").addEventListener("click", () => { $("tab-sheet").classList.remove("hidden"); drawTabSheet(); });
  $("tsd-close").addEventListener("click", () => $("tab-sheet").classList.add("hidden"));

  // ---------------------------------------------------------------- events from native
  const handlers = {
    mode(e) {
      mode = e.mode in MODES ? e.mode : "idle";
      applyMode();
      if (mode === "listening" && avatar) { setMood(curMood === "sleep" ? "neutral" : curMood); try { avatar.lookAtCamera(300); } catch (e) {} }
    },
    speak(e) {
      speakWords = e.words || []; speaking = true;
      clearTimeout(speakFallback); speakFallback = setTimeout(lipFallback, 900);
      planGestures(speakWords.length);
    },
    word(e) { lipWord(e.i); },
    speakEnd() {
      speaking = false; clearTimeout(speakFallback); if (avatar) { try { avatar.resetLips(); } catch (e) {} }
      stopGestures();
      clearTimeout(moodFade);       // a minute after she stops talking her face settles back to neutral
      moodFade = setTimeout(() => { if (curMood !== "sleep" && !speaking) { curMood = "neutral"; setMood("neutral"); } }, 60000);
    },
    mood(e) { clearTimeout(moodFade); curMood = e.mood || "neutral"; setMood(curMood); },
    level(e) { level = Math.max(level, e.level); window.__micLevel = e.level; },
    player(e) {
      playerMedia = !!(e.open && e.media);
      if (e.live !== undefined) window.__spectrumLive = !!e.live;
      if (!playerMedia) window.__spectrumLive = false;
      reportPanelRect();
    },
    localai(e) { showLocalAi(e); showAiMode(e); },
    tabstats(e) { showTabStats(e); },
    tabControl(e) { showTabControl(e); },
    suggest(e) {
      document.querySelectorAll("#chat .msg.ask .ask-btns").forEach((b) => b.remove());     // an older question is over
      if (e.done || !e.text) return;
      const el = addMsg("jarvis ask", e.text);
      const row = document.createElement("div"); row.className = "ask-btns";
      row.innerHTML = '<button type="button" class="yes">Yes</button><button type="button" class="no">No</button>';
      row.querySelector(".yes").onclick = () => { native.answerQuestion(true); row.remove(); };
      row.querySelector(".no").onclick = () => { native.answerQuestion(false); row.remove(); };
      el.appendChild(row); $("chat").scrollTop = $("chat").scrollHeight;
    },
    brain(e) { showBrain(e); },
    info(e) { infoOpen = !!e.open; reportPanelRect(); },
    spectrum(e) { window.__bands = e.bands; window.__bandsAt = performance.now(); },
    partial(e) { if (!partialEl) partialEl = addMsg("you partial", e.text); else partialEl.textContent = e.text; $("chat").scrollTop = $("chat").scrollHeight; },
    heard(e) { addMsg("you", e.text); },
    reply(e) {
      const el = addMsg("jarvis", e.text);
      if (e.source) { const s = document.createElement("small"); s.className = "src"; s.textContent = e.source; el.appendChild(s); }
    },
    toast(e) { toast(e.text); },
    devices(e) {
      roomTemp = e.roomTemp ?? null; roomHum = e.roomHumidity ?? null; musicSync = e.musicSync !== false; followScale = e.followScale || 100; musicBright = e.musicBrightness || 100; renderDevices(e.list || []);
      if (sheetDevice && !$("device-sheet").classList.contains("hidden")) { const d = (e.list || []).find((x) => x.id === sheetDevice.id); if (d) { sheetDevice = d; renderEffects(d); } }
    },
    weather(e) { renderWeather(e); },
    status(e) {
      status = e;
      $("chip-ai").classList.toggle("on", !!e.ai); $("chip-home").classList.toggle("on", !!e.home); $("chip-cam").classList.toggle("on", !!e.cam);
      $("chip-wake").classList.toggle("on", !!e.wake); $("chip-alerts").classList.toggle("on", !!e.alerts);
      standby = !!e.standby; $("chip-wake").classList.toggle("warn", standby);
      if (!$("chip-wake").classList.contains("live")) $("chip-wake-text").textContent = wakeChipText();
      if (e.battery != null) $("battery").textContent = `${e.battery}%`;
      present = !!e.present; renderEnv();
      if (e.privacy) {
        $("vision-status").textContent = "PRIVACY MODE"; $("cam-idle").textContent = "Camera off · say “turn on the camera”";
        camTracks = []; camLoaded = false; lastFrameAt = 0; camDirty = true; $("tracks").innerHTML = "";   // no frozen last picture
      }
      else { $("cam-idle").textContent = "NO SIGNAL"; if (!e.cam) $("vision-status").textContent = "CAMERA OFFLINE"; }
      $("vision-panel").classList.toggle("privacy", !!e.privacy);
    },
    focus(e) { focusEndsAt = e.endsAt || 0; $("focus-label").textContent = ""; handlers.mode({ mode }); },
    presence(e) { present = e.present; addMsg("sys", e.present ? "— PRESENCE CONFIRMED —" : "— ROOM EMPTY · SECURITY WATCH —"); },
    dim(e) { $("dim").classList.toggle("hidden", !e.dim); if (avatar) setMood(e.dim ? "sleep" : curMood); },
    event(e) { addEvent(e); if (!e.quiet && (e.kind === "unknown" || e.kind === "heater")) toast(e.text); },
    timeline(e) { $("events").innerHTML = ""; (e.list || []).slice(-40).forEach((x) => addEvent(x)); },
    reminders(e) { reminders = e.list || []; $("rem-count").textContent = reminders.length ? `${reminders.length} REMINDER${reminders.length > 1 ? "S" : ""}` : ""; },
    usage(e) { usage = e; renderUsage(); },
    identity(e) {},
    agenda(e) { renderAgenda(e); },
    mail(e) { renderMail(e); },
    models(e) {                                                 // answer to LIST MODELS on a provider card
      const el = document.querySelector(`#providers .prov[data-id="${e.id}"]`); if (!el) return;
      if (e.error || !(e.list || []).length) { el.querySelector(".p-note").textContent = "Could not list models: " + (e.error || "the provider returned none") + ". You can still type the model id."; return; }
      try { localStorage.setItem("sofia.models." + e.id, JSON.stringify({ at: Date.now(), list: e.list })); } catch (x) {}
      providerPicker(el, e.list);
      el.querySelector(".p-note").textContent = `${e.list.length} models from the provider. Tap one to use it.`;
    },
    conversation(e) { convUntil = e.until || 0; renderConv(); },
    overheard() { if (partialEl) { partialEl.remove(); partialEl = null; } },
    needsSetup() { openSettings(true); },
    setting(e) {          // changed by voice: keep an open settings form in step, so SAVE doesn't put the old value back
      if ($("settings").classList.contains("hidden")) return;
      const el = $(e.field); if (!el) return;
      if (e.field === "f-voice") fillVoices(e.value || "");
      else if (el.type === "checkbox") el.checked = !!e.value;
      else el.value = String(e.value ?? "");
      if (e.field === "f-rate" || e.field === "f-pitch") showRange();
    },
  };
  window.hud.event = (json) => { const e = typeof json === "string" ? JSON.parse(json) : json; const h = handlers[e.type]; if (h) h(e); };

  // ---------------------------------------------------------------- settings
  /** Settings > Tab control: which of its Android permissions are on. */
  function showTabControl(st) {
    const set = (id, ok, yes, no) => { const el = $(id); if (!el) return; el.textContent = ok ? yes : no; el.className = "state " + (ok ? "ok" : "no"); };
    set("st-tc-access", st.accessibility, st.connected ? "✓ on" : "✓ on (connecting)", "off");
    set("st-tc-contacts", st.contacts, "✓ allowed", "not allowed");
    set("st-tc-write", st.writeSettings, "✓ allowed", "not allowed");
    set("st-tc-dnd", st.dnd, "✓ allowed", "not allowed");
    set("st-tc-overlay", st.overlay, "✓ allowed", "not allowed");
  }
  document.querySelectorAll("[data-allow]").forEach((b) => b.addEventListener("click", () => native.allowTabControl && native.allowTabControl(b.dataset.allow)));
  /** Settings > Camera & presence > Your PC: whether the PC has asked lately (the code stays hidden until SHOW). */
  function showPcLink() {
    if (!native.pcLinkInfo) return;
    const i = JSON.parse(native.pcLinkInfo()), el = $("st-pc");
    const seen = i.seenAgoS, linked = i.on && seen >= 0 && seen < 30;
    el.textContent = !i.on ? "" : linked ? "✓ PC linked" : seen < 0 ? "waiting for your PC" : "PC not seen for " + Math.round(seen / 60) + " min";
    el.className = "state " + (linked ? "ok" : "no");
    $("pc-code").textContent = "••••-••••-••••-••••"; $("btn-pc-show").textContent = "SHOW";
  }
  $("btn-pc-show").addEventListener("click", () => {
    const shown = $("btn-pc-show").textContent === "HIDE";
    $("pc-code").textContent = shown ? "••••-••••-••••-••••" : (native.pcLinkCode ? native.pcLinkCode() : "");
    $("btn-pc-show").textContent = shown ? "SHOW" : "HIDE";
  });
  $("btn-pc-new").addEventListener("click", () => {
    if (!confirm("Make a new link code? Your PC must then be linked again with it.")) return;
    $("pc-code").textContent = native.pcLinkNewCode ? native.pcLinkNewCode() : ""; $("btn-pc-show").textContent = "HIDE";
  });
  $("f-pc-link").addEventListener("change", (e) => { if (native.setPcLink) native.setPcLink(e.target.checked); setTimeout(showPcLink, 300); });
  // the switch works as soon as it is flipped (off stops her using other apps there and then), not only on SAVE
  $("f-tab-control").addEventListener("change", (e) => native.setTabControl && native.setTabControl(e.target.checked));

  function openSettings(firstRun) {
    const s = JSON.parse(native.getSettings());
    const state = (el, ok) => { el.textContent = ok ? "✓ saved" : "not set"; el.className = "state " + (ok ? "ok" : "no"); };
    state($("st-claude"), s.hasClaudeKey); state($("st-mail"), s.hasMailPass); $("f-mail-user").value = s.mailUser || ""; $("f-mail-pass").value = ""; state($("st-tuya"), s.hasTuya);
    $("f-claude").value = ""; $("f-tuya-id").value = ""; $("f-tuya-secret").value = "";
    $("f-title").value = s.userTitle || ""; $("f-region").value = s.tuyaRegion || "eu"; $("f-lang").value = s.speechLang || "en-IN"; $("f-home").value = s.homeAddress || ""; $("f-local").value = s.localAi || "small"; showLocalAi();
    $("f-wake").checked = !!s.wakeEnabled; $("f-listen-bg").checked = s.listenBackground !== false; $("f-tab-control").checked = !!s.tabControl; $("f-pc-link").checked = !!s.pcLink; showPcLink();
    showTabControl(JSON.parse(native.tabControlStatus ? native.tabControlStatus() : "{}"));
     $("f-conv").value = s.conversationMinutes ?? 30; $("f-thr").value = String(s.wakeThreshold <= 0.3 ? 0.25 : s.wakeThreshold >= 0.45 ? 0.5 : 0.35);
    $("f-presence").checked = !!s.presenceEnabled; $("f-privacy").checked = !!s.privacyMode; $("f-preview").checked = !!s.previewEnabled; $("f-visitor-ask").checked = s.visitorAsk !== false; $("f-visitor-use").checked = !!s.visitorsMayUse; $("f-away").value = s.awaySeconds || 120; $("f-heater").value = s.heaterMaxMinutes || 120; $("f-mood").value = s.moodCheckHours ?? 1;
    $("f-topic").value = s.ntfyTopic || ""; $("f-server").value = s.ntfyServer || "https://ntfy.sh";
    $("f-claude-model").value = s.claudeModel || "claude-opus-5-5"; claudePicker(); aiProviders = s.providers || []; renderProviders(s.aiProvider || "anthropic");
    $("f-alerts").checked = !!s.alertsEnabled; $("f-al-unknown").checked = !!s.alertUnknown; $("f-al-arrive").checked = !!s.alertArrive;
    $("f-al-heater").checked = !!s.alertHeater; $("f-al-battery").checked = !!s.alertBattery; $("f-al-rem").checked = !!s.alertReminders; $("f-al-mail").checked = s.mailAnnounce !== false;
    renderRoutines();
    const faces = $("faces"); faces.innerHTML = (s.faces || []).length ? "" : '<span class="muted small">Nobody learned yet.</span>';
    for (const n of s.faces || []) { const f = document.createElement("span"); f.className = "face"; f.innerHTML = `<span></span><button title="Forget">✕</button>`; f.querySelector("span").textContent = n; f.querySelector("button").addEventListener("click", () => { if (s.hasFacePass && !$("f-face-pass").value) { toast("Type the face passcode first"); return; } native.forgetFace(n, $("f-face-pass").value); setTimeout(() => openSettingsTab("people"), 600); }); faces.appendChild(f); }
    $("setup-note").textContent = firstRun
      ? "Welcome. Paste your Claude API key (console.anthropic.com) and your Tuya Access ID and Secret (platform.tuya.com → your project → Overview). They are stored encrypted on this tablet."
      : "Keys are stored encrypted on this tablet and never shown again. Leave a key field empty to keep the saved one.";
    $("f-persona").value = s.persona || "british"; $("f-length").value = s.replyLength || "normal"; $("f-humour").value = s.humour || "some";
    $("f-custom-persona").value = s.customPersona || ""; fillVoices(s.voiceName || "");
    $("f-rate").value = s.speechRate || 1.02; $("f-pitch").value = s.speechPitch || 1.0; showRange();
    Object.keys(keyEdits).forEach((k) => delete keyEdits[k]); renderLocalDevices();
    $("f-mem-auto").checked = s.memoryAuto !== false; $("f-habit-tips").checked = s.habitTips !== false; renderHabits(); $("f-summary").value = s.summaryTime || ""; renderMemory();
    state($("st-pass"), s.hasFacePass); $("f-face-pass").value = ""; $("f-new-pass").value = "";
    showTab(firstRun ? "ai" : "general");
    $("settings").classList.remove("hidden");
  }
  // ---- model picker: a searchable, filterable list (Claude's models and each provider's) ----
  const CLAUDE_LIST = [
    { id: "claude-opus-5-5", name: "Claude Opus 5.5", note: "best balance", priceIn: 4, priceOut: 20, tools: true, vision: true },
    { id: "claude-sonnet-5-5", name: "Claude Sonnet 5.5", note: "half the price", priceIn: 2, priceOut: 10, tools: true, vision: true },
    { id: "claude-haiku-5-5", name: "Claude Haiku 5.5", note: "fastest, cheapest", priceIn: 0.1, priceOut: 0.5, tools: true, vision: true },
    { id: "claude-fable-5-2", name: "Claude Fable 5.2", note: "most capable", priceIn: 8, priceOut: 40, tools: true, vision: true },
  ];
  const money = (v) => v == null ? "" : v === 0 ? "0" : v < 0.1 ? String(+v.toFixed(3)) : v < 10 ? String(+v.toFixed(2)) : String(Math.round(v));
  const ctxText = (n) => !n ? "" : n >= 1e6 ? (+(n / 1e6).toFixed(1)) + "M" : Math.round(n / 1000) + "k";
  /**
   * Renders a model list into [host]: search, filter chips (only those the data supports), sort, and rows.
   * [current] is the chosen id; [onPick](model) runs when a row is tapped.
   */
  function modelPicker(host, list, current, onPick) {
    const has = (k) => list.some((m) => m[k] != null);
    const priced = list.some((m) => m.priceIn != null), chatInfo = list.some((m) => m.chat === false);
    const TESTS = { chat: (m) => m.chat !== false, free: (m) => m.priceIn === 0 && m.priceOut === 0, cheap: (m) => m.priceIn != null && m.priceIn < 1,
      tools: (m) => m.tools === true, vision: (m) => m.vision === true };
    const useful = (k) => { const n = list.filter(TESTS[k]).length; return n > 0 && n < list.length; };   // a filter that keeps none or all is noise
    const chips = [
      chatInfo && ["chat", "Chat models", true], priced && ["free", "Free"], priced && ["cheap", "Under $1"],
      has("tools") && ["tools", "Can use tools"], has("vision") && ["vision", "Sees images"],
    ].filter((c) => c && useful(c[0]));
    host.innerHTML = `<div class="mp">
        <div class="mp-bar"><input class="mp-q" type="search" placeholder="Search ${list.length} models" autocomplete="off" spellcheck="false">
          <select class="mp-sort"><option value="name">A–Z</option>${priced ? '<option value="cheap">Cheapest first</option>' : ""}${has("created") ? '<option value="new">Newest first</option>' : ""}${has("context") ? '<option value="ctx">Biggest memory</option>' : ""}</select></div>
        ${chips.length ? `<div class="chips-row mp-chips">${chips.map(([k, l, on]) => `<button type="button" data-f="${k}" class="${on ? "on" : ""}">${l}</button>`).join("")}</div>` : ""}
        <div class="mp-count"></div><div class="mp-list" role="listbox"></div></div>`;
    const q = host.querySelector(".mp-q"), sort = host.querySelector(".mp-sort"), box = host.querySelector(".mp-list");
    let chosen = current;
    const draw = () => {
      const words = q.value.toLowerCase().split(/\s+/).filter(Boolean);
      const on = new Set([...host.querySelectorAll(".mp-chips .on")].map((b) => b.dataset.f));
      const rows = list.filter((m) => {
        const hay = (m.id + " " + (m.name || "") + " " + (m.note || "")).toLowerCase();
        if (words.some((w) => !hay.includes(w))) return false;
        if (on.has("chat") && m.chat === false) return false;
        if (on.has("free") && !(m.priceIn === 0 && m.priceOut === 0)) return false;
        if (on.has("cheap") && !(m.priceIn != null && m.priceIn < 1)) return false;
        if (on.has("tools") && m.tools !== true) return false;
        if (on.has("vision") && m.vision !== true) return false;
        return true;
      });
      const by = sort.value;
      rows.sort((a, b) => by === "cheap" ? ((a.priceIn ?? 1e9) + (a.priceOut ?? 0) / 4) - ((b.priceIn ?? 1e9) + (b.priceOut ?? 0) / 4)
        : by === "new" ? (b.created || 0) - (a.created || 0) : by === "ctx" ? (b.context || 0) - (a.context || 0)
        : (a.name || a.id).localeCompare(b.name || b.id));
      const cur = rows.findIndex((m) => m.id === chosen); if (cur > 0) rows.unshift(rows.splice(cur, 1)[0]);   // the model in use first
      host.querySelector(".mp-count").textContent = (rows.length === list.length ? `${list.length} models` : `${rows.length} of ${list.length} models`) + (rows.length > 150 ? " · showing 150, search to narrow" : "");
      box.innerHTML = rows.slice(0, 150).map((m) => {
        const price = m.priceIn == null ? "" : (m.priceIn === 0 && m.priceOut === 0) ? '<i class="t free">free</i>' : `<i class="t">$${money(m.priceIn)} / $${money(m.priceOut)}</i>`;
        const tags = [price, m.tools === true ? '<i class="t ok">tools</i>' : m.tools === false ? '<i class="t warn" title="Sofia needs tools to control devices, timers and routines">no tools</i>' : "",
          m.vision ? '<i class="t">images</i>' : "", m.context ? `<i class="t">${ctxText(m.context)} memory</i>` : ""].join("");
        const title = m.name && m.name !== m.id ? m.name : m.id;
        return `<button type="button" class="mp-row${m.id === chosen ? " on" : ""}" data-id="${esc(m.id)}"><span class="mp-n"><b>${esc(title)}</b>${m.note ? `<em>${esc(m.note)}</em>` : ""}<small>${title !== m.id ? esc(m.id) : ""}</small></span><span class="mp-tags">${tags}</span></button>`;
      }).join("") || '<div class="mp-empty">No models match. Clear the search or a filter.</div>';
    };
    q.addEventListener("input", draw); sort.addEventListener("change", draw);
    host.querySelectorAll(".mp-chips button").forEach((b) => b.addEventListener("click", () => { b.classList.toggle("on"); draw(); }));
    box.addEventListener("click", (ev) => {
      const row = ev.target.closest(".mp-row"); if (!row) return;
      chosen = row.dataset.id; onPick(list.find((m) => m.id === chosen)); draw();
    });
    draw();
  }
  function providerPicker(el, list) {
    modelPicker(el.querySelector(".mp-host"), list, el.querySelector(".p-model").value.trim(), (m) => {
      el.querySelector(".p-model").value = m.id;
      if (m.priceIn != null) { el.querySelector(".p-in").value = m.priceIn; el.querySelector(".p-out").value = m.priceOut ?? 0; }
      aiProviders = readProviders(); fillAiSelect($("f-ai").value);
    });
  }
  function claudePicker() {
    modelPicker($("claude-picker"), CLAUDE_LIST, $("f-claude-model").value, (m) => { $("f-claude-model").value = m.id; renderAiChoices(); });
  }

  // ---- Settings > AI: Claude model + extra OpenAI-style providers ----
  let aiProviders = [];
  const esc = (v) => String(v ?? "").replace(/&/g, "&amp;").replace(/"/g, "&quot;").replace(/</g, "&lt;");
  function readProviders() {                                   // what is typed in the cards right now
    return [...document.querySelectorAll("#providers .prov")].map((el) => ({
      id: el.dataset.id, hasKey: el.dataset.haskey === "1",
      name: el.querySelector(".p-name").value.trim(), baseUrl: el.querySelector(".p-url").value.trim(), model: el.querySelector(".p-model").value.trim(),
      key: el.querySelector(".p-key").value.trim(), priceIn: Number(el.querySelector(".p-in").value) || 0, priceOut: Number(el.querySelector(".p-out").value) || 0,
    }));
  }
  function renderProviders(selected) {
    const box = $("providers"); box.innerHTML = "";
    for (const p of aiProviders) {
      const el = document.createElement("div"); el.className = "prov"; el.dataset.id = p.id; el.dataset.haskey = p.hasKey ? "1" : "0";
      el.innerHTML = `<div class="grid">
          <label>Name<input class="p-name" type="text" value="${esc(p.name)}"></label>
          <label>API address (base URL)<input class="p-url" type="text" value="${esc(p.baseUrl)}" placeholder="https://…/v1" autocomplete="off" spellcheck="false"></label>
          <label><span>API key <span class="state ${p.hasKey ? "ok" : "no"}">${p.hasKey ? "✓ saved" : "not set"}</span></span><input class="p-key" type="password" value="${esc(p.key || "")}" placeholder="${p.hasKey ? "leave empty to keep the saved key" : "paste the provider's key"}" autocomplete="off"></label>
          <label class="span2">Model in use<span class="row"><input class="p-model" type="text" value="${esc(p.model)}" placeholder="pick from the list below, or type the model id" autocomplete="off" spellcheck="false"><button class="btn mini p-list" type="button">↻ LIST MODELS</button></span></label>
          <div class="span2 mp-host"></div>
          <label>Price per million input tokens (USD, optional)<input class="p-in" type="number" min="0" step="0.01" value="${p.priceIn || ""}"></label>
          <label>Price per million output tokens (USD, optional)<input class="p-out" type="number" min="0" step="0.01" value="${p.priceOut || ""}"></label>
        </div>
        <div class="prov-foot"><span class="muted p-note">Prices are only for the cost estimate on the usage bar.</span><button class="btn mini p-remove" type="button">REMOVE</button></div>`;
      el.querySelector(".p-list").addEventListener("click", () => {
        el.querySelector(".p-note").textContent = "Asking the provider for its models…";
        native.listModels(JSON.stringify({ id: p.id, baseUrl: el.querySelector(".p-url").value.trim(), key: el.querySelector(".p-key").value.trim() }));
      });
      el.querySelector(".p-remove").addEventListener("click", () => { aiProviders = readProviders().filter((x) => x.id !== p.id); renderProviders($("f-ai").value); });
      let cached = null; try { cached = JSON.parse(localStorage.getItem("sofia.models." + p.id) || "null"); } catch (x) {}
      if (cached && cached.list && cached.list.length) { setTimeout(() => providerPicker(el, cached.list), 0); el.querySelector(".p-note").textContent = `${cached.list.length} models (tap ↻ to refresh). Tap one to use it.`; }
      else if (p.hasKey && p.baseUrl) setTimeout(() => el.querySelector(".p-list").click(), 300);
      el.querySelector(".p-name").addEventListener("change", () => { aiProviders = readProviders(); fillAiSelect($("f-ai").value); });
      box.appendChild(el);
    }
    fillAiSelect(selected);
  }
  function fillAiSelect(selected) {
    const sel = $("f-ai");
    sel.innerHTML = '<option value="anthropic">Claude (Anthropic)</option>' + aiProviders.map((p) => `<option value="${esc(p.id)}">${esc(p.name || "Provider")}${p.model ? " · " + esc(p.model) : ""}</option>`).join("");
    sel.value = [...sel.options].some((o) => o.value === selected) ? selected : "anthropic";
    showAiChoice();
  }
  // "AI in use" as cards: name, model, price, key and tool status; tap one to choose it
  function renderAiChoices() {
    const box = $("ai-choices"); if (!box) return;
    const id = $("f-ai").value;
    let st = {}; try { st = JSON.parse(native.getSettings()); } catch (e) {}
    const claudeModel = CLAUDE_LIST.find((m) => m.id === $("f-claude-model").value) || CLAUDE_LIST[0];
    const cachedModel = (p) => { try { return (JSON.parse(localStorage.getItem("sofia.models." + p.id) || "null")?.list || []).find((m) => m.id === p.model); } catch (e) { return null; } };
    const items = [{ id: "anthropic", name: "Claude", by: "Anthropic", model: claudeModel.name, modelId: claudeModel.id, priceIn: claudeModel.priceIn, priceOut: claudeModel.priceOut,
        hasKey: !!st.hasClaudeKey, tools: true }]
      .concat(aiProviders.map((p) => { const m = cachedModel(p); return { id: p.id, name: p.name || "Provider", by: (p.baseUrl || "").replace(/^https?:\/\//, "").split("/")[0],
        model: m && m.name ? m.name : p.model, modelId: p.model, priceIn: p.priceIn, priceOut: p.priceOut, hasKey: p.hasKey || !!p.key, tools: m ? m.tools : null,
        free: !!m && m.priceIn === 0 && m.priceOut === 0 }; }));
    box.innerHTML = items.map((it) => {
      const problems = [!it.hasKey && "no key", !it.modelId && "no model chosen"].filter(Boolean);
      const price = it.priceIn || it.priceOut ? `$${money(it.priceIn)} / $${money(it.priceOut)}` : !it.modelId ? "" : it.free ? "free" : "price not set";
      return `<button type="button" role="radio" aria-checked="${it.id === id}" class="ai-card${it.id === id ? " on" : ""}${problems.length ? " bad" : ""}" data-id="${esc(it.id)}">
          <span class="ai-dot"></span>
          <span class="ai-main"><b>${esc(it.name)}</b><small>${esc(it.by)}</small></span>
          <span class="ai-model">${it.modelId ? esc(it.model || it.modelId) : "—"}</span>
          <span class="ai-tags">${price ? `<i class="t">${price}</i>` : ""}${it.tools === true ? '<i class="t ok">tools</i>' : it.tools === false ? '<i class="t warn">no tools</i>' : ""}${problems.map((p) => `<i class="t warn">${p}</i>`).join("")}${it.id === id ? '<i class="t use">IN USE</i>' : ""}</span>
        </button>`;
    }).join("");
    box.querySelectorAll(".ai-card").forEach((c) => c.addEventListener("click", () => {
      $("f-ai").value = c.dataset.id; showAiChoice();
      const card = document.querySelector(`#providers .prov[data-id="${c.dataset.id}"]`); if (card && c.classList.contains("bad")) card.scrollIntoView({ behavior: "smooth", block: "center" });
    }));
  }
  // The Claude model box only matters while Claude is the AI in use: hide it otherwise, and say what is in use.
  function showAiChoice() {
    const id = $("f-ai").value, claude = id === "anthropic";
    $("claude-model-row").style.display = claude ? "" : "none";
    const p = aiProviders.find((x) => x.id === id);
    $("ai-now").textContent = claude ? "" : `Sofia uses ${p && p.name ? p.name : "this provider"}${p && p.model ? " with the model " + p.model : ""} (set in its card below). The Claude model is ignored while it is chosen.`;
    document.querySelectorAll("#providers .prov").forEach((el) => { el.style.borderColor = el.dataset.id === id ? "var(--cyan)" : ""; });
    renderAiChoices();
  }
  $("f-ai").addEventListener("change", showAiChoice);
  $("btn-add-provider").addEventListener("click", () => {
    const [name, baseUrl] = $("f-preset").value.split("|");
    aiProviders = readProviders();
    const id = "p" + Date.now().toString(36);
    aiProviders.push({ id, name: name === "Custom" ? "" : name, baseUrl, model: "", priceIn: 0, priceOut: 0, hasKey: false });
    renderProviders(id);
  });

  // ---- Settings > Memory ----
  function renderMemory() {
    let m = { facts: [], sessions: [], diaryDays: 0 };
    try { m = JSON.parse(native.getMemory ? native.getMemory() : "{}"); } catch (e) {}
    const box = $("memlist"); box.innerHTML = "";
    const when = (t) => new Date(t).toLocaleDateString("en-GB", { day: "numeric", month: "short" });
    if (!(m.facts || []).length) box.innerHTML = '<div class="muted small">Nothing saved yet. Talk to her for a while; key points appear here a few minutes after each conversation.</div>';
    (m.facts || []).forEach((f) => {
      const el = document.createElement("div"); el.className = "mem";
      el.innerHTML = '<div><span></span><small></small></div><button title="Forget">✕</button>';
      el.querySelector("span").textContent = f.text; el.querySelector("small").textContent = when(f.t);
      el.querySelector("button").addEventListener("click", () => { native.forgetMemory(f.text); el.remove(); });
      box.appendChild(el);
    });
    (m.sessions || []).slice(0, 3).forEach((x) => {
      const el = document.createElement("div"); el.className = "mem talk"; el.innerHTML = "<div><span></span><small></small></div>";
      el.querySelector("span").textContent = "Talked about: " + x.text; el.querySelector("small").textContent = when(x.t); box.appendChild(el);
    });
    $("mem-info").textContent = `${(m.facts || []).length} things remembered · diary for ${m.diaryDays || 0} day${m.diaryDays === 1 ? "" : "s"} (kept 30 days)`;
  }
  let memClearArmed = 0;
  $("btn-mem-clear").addEventListener("click", () => {
    if (Date.now() - memClearArmed < 4000) { native.clearMemory(); memClearArmed = 0; $("btn-mem-clear").textContent = "FORGET EVERYTHING"; setTimeout(renderMemory, 400); return; }
    memClearArmed = Date.now(); $("btn-mem-clear").textContent = "TAP AGAIN TO ERASE";
    setTimeout(() => { $("btn-mem-clear").textContent = "FORGET EVERYTHING"; }, 4000);
  });

  // ---- Settings > Personality ----
  function fillVoices(selected) {
    let list = [];
    try { list = JSON.parse(native.getVoices ? native.getVoices() : "[]"); } catch (e) {}
    const sel = $("f-voice");
    sel.innerHTML = '<option value="">Sofia (default British)</option>' + list.map((v, i) =>
      `<option value="${esc(v.name)}">${esc(v.accent)} ${i + 1}${v.online ? " · online" : ""}</option>`).join("");
    sel.value = [...sel.options].some((o) => o.value === selected) ? selected : "";
  }
  const showRange = () => { $("v-rate").textContent = Number($("f-rate").value).toFixed(2) + "×"; $("v-pitch").textContent = Number($("f-pitch").value).toFixed(2); };
  $("f-rate").addEventListener("input", showRange); $("f-pitch").addEventListener("input", showRange);
  $("btn-test-voice").addEventListener("click", () => native.testVoice($("f-voice").value, Number($("f-rate").value), Number($("f-pitch").value)));

  // ---- Settings > Routines (changes apply at once) ----
  function renderRoutines() {
    let list = [];
    try { list = JSON.parse(native.getRoutines ? native.getRoutines() : "[]"); } catch (e) {}
    const box = $("routines"); box.innerHTML = list.length ? "" : '<div class="muted small" style="padding:12px 0">No routines yet. Tap “+ Add routine”, or tell Sofia what you\'d like her to do and when.</div>';
    list.forEach((r) => {
      const el = document.createElement("div"); el.className = "rtn" + (r.enabled ? "" : " off");
      el.innerHTML = '<div><b></b><div class="w"></div><div class="d"></div></div><button class="play" title="Try it now">▶</button><label class="switch"><input type="checkbox"><span></span></label><button class="del" title="Delete">✕</button>';
      el.querySelector("b").textContent = r.name; el.querySelector(".w").textContent = r.when; el.querySelector(".d").textContent = r.does;
      const sw = el.querySelector("input"); sw.checked = r.enabled;
      sw.addEventListener("change", () => { native.setRoutineEnabled(r.id, sw.checked); el.classList.toggle("off", !sw.checked); });
      el.querySelector(".del").addEventListener("click", () => { if (confirm(`Delete the routine “${r.name}”?`)) { native.deleteRoutine(r.id); el.remove(); } });
      el.querySelector(".play").addEventListener("click", () => { native.testRoutine && native.testRoutine(r.id); rfToast(`Running “${r.name}”`); });
      el.firstElementChild.addEventListener("click", () => openRoutineForm(r));
      box.appendChild(el);
    });
  }

  // ---- Settings > Routines: what Sofia has learned and what she suggests ----
  function renderHabits() {
    const box = $("habit-box"); if (!box || !native.getHabits) return;
    let h = {}; try { h = JSON.parse(native.getHabits()); } catch (e) { return; }
    const sug = h.suggestions || [], learned = h.habits || [];
    const need = Math.max(0, 4 - (h.days || 0));
    box.innerHTML = `<div class="hb-note">${h.days ? `Learning from ${h.days} day${h.days > 1 ? "s" : ""} of your life with Sofia.` : "Sofia has only just started learning."}${need ? ` Suggestions start after about ${need} more day${need > 1 ? "s" : ""}.` : ""}</div>` +
      (sug.length ? `<div class="hb-title">Suggestions</div>` + sug.map((x, i) => `<div class="hb-sug"><span>💡 You usually ${esc(x.text)}.</span><span class="hb-btns"><button type="button" class="btn mini" data-i="${i}" data-a="use">SET IT UP</button><button type="button" class="link" data-i="${i}" data-a="no">NO THANKS</button></span></div>`).join("") : "") +
      (learned.length ? `<div class="hb-title">What Sofia has noticed</div><div class="hb-list">${learned.map((x) => `<span class="hb-chip"><b>${esc(x.time.replace(/^0/, ""))}</b> ${esc(x.text.replace(/ around \d{1,2}(:\d{2})? (am|pm)/, ""))}</span>`).join("")}</div>` : "");
    box.querySelectorAll("[data-a]").forEach((b) => b.addEventListener("click", () => {
      const x = sug[+b.dataset.i];
      if (b.dataset.a === "use") openRoutineForm(x.routine, true);
      else { native.dismissHabitSuggestion(x.id); setTimeout(renderHabits, 300); }
    }));
  }

  // ---- routine form: add or change a routine by tapping ----
  const RF_DAYS = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
  // every kind of step: [type, label, group, which devices can do it (null = no device)]
  const RF_STEPS = [
    ["on", "Turn on", "Devices", (d) => d.switchable], ["off", "Turn off", "Devices", (d) => d.switchable],
    ["brightness", "Brightness", "Devices", (d) => d.dimmable], ["colour", "Colour", "Devices", (d) => d.colour],
    ["warmth", "White: warm ↔ cool", "Devices", (d) => d.warmth], ["mode", "Light mode", "Devices", (d) => (d.modes || []).length > 0],
    ["timer", "Auto switch-over timer", "Devices", (d) => d.switchable],
    ["say", "Say something", "Sofia", null], ["music", "Play music", "Sofia", null], ["briefing", "Give the briefing", "Sofia", null],
    ["notify", "Send to my phone", "Sofia", null], ["privacy", "Privacy mode (camera)", "Sofia", null], ["pc", "My PC: lock or wake", "Sofia", null], ["wait", "Wait", "Sofia", null],
  ];
  const RF_TYPES = RF_STEPS.map((s) => [s[0], s[1]]);
  const RF_COLOURS = [["warm white", "#ffd9a0"], ["white", "#f4f8ff"], ["red", "#ff3b3b"], ["orange", "#ff8a1f"], ["yellow", "#ffe03b"], ["green", "#3bdc5a"],
    ["teal", "#20c9b0"], ["cyan", "#2fe0ff"], ["blue", "#3b6bff"], ["purple", "#8a4bff"], ["violet", "#b26bff"], ["pink", "#ff5fb4"], ["magenta", "#ff3bd8"]];
  const KIND_ICON = { light: "💡", plug: "🔌", switch: "🎚️", motion: "🏃", climate: "🌡️", fan: "🌀", device: "📟" };
  const METRIC = {
    temperature: { label: "Temperature", unit: "°C", ops: [["above", "goes above"], ["below", "goes below"]], step: 0.5 },
    humidity: { label: "Humidity", unit: "%", ops: [["above", "goes above"], ["below", "goes below"]], step: 1 },
    lux: { label: "Light level", unit: "lux", ops: [["below", "goes below (getting dark)"], ["above", "goes above (getting bright)"]], step: 5 },
    power: { label: "Power use", unit: "W", ops: [["above", "goes above"], ["below", "goes below"]], step: 1 },
    motion: { label: "Motion", unit: "", ops: [["detected", "sees motion"], ["clear", "stops seeing motion"]] },
    state: { label: "On / off", unit: "", ops: [["on", "is turned on"], ["off", "is turned off"]] },
  };
  let rfDevices = [], rfEditing = null, rfConfirm = false;
  const devLabel = (d) => `${KIND_ICON[d.kind] || "📟"} ${d.name}${d.online === false ? " (offline)" : ""}`;
  function rfToast(text) { const t = $("toast"); t.textContent = text; t.classList.remove("hidden"); clearTimeout(rfToast.t); rfToast.t = setTimeout(() => t.classList.add("hidden"), 2500); }
  function rfMsg(html, err) { const m = $("rf-msg"); m.innerHTML = html; m.classList.toggle("hidden", !html); m.classList.toggle("err", !!err); }
  function rfDaysRow(days) {
    const row = $("rf-days"); row.innerHTML = "";
    RF_DAYS.forEach((d, i) => {
      const b = document.createElement("button"); b.type = "button"; b.textContent = d; b.dataset.day = i + 1;
      if (!days.length || days.includes(i + 1)) b.classList.add("on");
      b.addEventListener("click", () => { b.classList.toggle("on"); rfChanged(); }); row.appendChild(b);
    });
  }
  function renumberSteps() { [...$("rf-acts").querySelectorAll(".rf-step")].forEach((s, i) => { s.querySelector(".rf-i").textContent = i + 1; }); }
  function rfAction(a) {
    const row = document.createElement("div"); row.className = "rf-step";
    const groups = ["Devices", "Sofia"].map((g) => `<optgroup label="${g === "Devices" ? "Your devices" : "Sofia"}">${RF_STEPS.filter((s) => s[2] === g)
      .map(([v, l, , can]) => `<option value="${v}"${can && !rfDevices.some(can) ? " disabled" : ""}>${l}</option>`).join("")}</optgroup>`).join("");
    row.innerHTML = `<span class="rf-i"></span><div class="rf-body"><div class="rf-line"><select class="rf-type">${groups}</select><select class="rf-dev"></select></div><div class="rf-v"></div></div><button type="button" class="rf-x" title="Remove step">✕</button>`;
    const type = row.querySelector(".rf-type"), dev = row.querySelector(".rf-dev"), v = row.querySelector(".rf-v");
    type.value = a.type || "on";
    const fill = (keep) => {
      const t = type.value, spec = RF_STEPS.find((s) => s[0] === t), can = spec && spec[3];
      // device picker: only devices that can do this step
      if (can) {
        const list = rfDevices.filter(can); const names = list.map((d) => d.name);
        dev.innerHTML = list.map((d) => `<option value="${esc(d.name)}">${esc(devLabel(d))}</option>`).join("") +
          (keep && a.device && !names.includes(a.device.trim()) ? `<option value="${esc(a.device)}">${esc(a.device)} (not found)</option>` : "") || '<option value="">No suitable device</option>';
        if (keep && a.device) dev.value = a.device.trim();
        dev.classList.remove("hidden");
      } else dev.classList.add("hidden");
      const val = keep ? (a.value || "") : "";
      const d = () => rfDevices.find((x) => x.name === dev.value) || {};
      if (t === "brightness") v.innerHTML = `<div class="rf-range"><span>🔅</span><input class="rf-val" type="range" min="1" max="100" value="${val || 60}"><b class="rf-rv">${val || 60}%</b></div>`;
      else if (t === "warmth") v.innerHTML = `<div class="rf-range warm"><span>Warm</span><input class="rf-val" type="range" min="0" max="100" value="${val || 30}"><span>Cool</span></div>`;
      else if (t === "colour") {
        v.innerHTML = `<div class="rf-sw">${RF_COLOURS.map(([n, c]) => `<button type="button" class="sw${(val || "warm white") === n ? " on" : ""}" data-c="${n}" title="${n}" style="--c:${c}"></button>`).join("")}<em class="rf-cn">${val || "warm white"}</em></div><input class="rf-val" type="hidden" value="${val || "warm white"}">`;
        v.querySelectorAll(".sw").forEach((b) => b.addEventListener("click", () => { v.querySelectorAll(".sw").forEach((x) => x.classList.remove("on")); b.classList.add("on");
          v.querySelector(".rf-val").value = b.dataset.c; v.querySelector(".rf-cn").textContent = b.dataset.c; rfChanged(); }));
      } else if (t === "mode") v.innerHTML = `<select class="rf-val">${(d().modes || ["white", "colour", "scene", "music"]).map((m) => `<option${m === val ? " selected" : ""}>${m}</option>`).join("")}</select>`;
      else if (t === "timer" || t === "wait") v.innerHTML = `<span class="rf-unit"><input class="rf-val" type="number" min="1" max="720" value="${val || (t === "wait" ? 5 : 30)}"><em>minutes${t === "timer" ? " (an on device turns off, an off one turns on)" : ", then the next steps"}</em></span>`;
      else if (t === "privacy") v.innerHTML = `<select class="rf-val"><option value="on">On: camera off, she stops watching</option><option value="off"${val === "off" ? " selected" : ""}>Off: camera back on</option></select>`;
      else if (t === "pc") v.innerHTML = `<select class="rf-val"><option value="lock">Lock it</option><option value="wake"${val === "wake" ? " selected" : ""}>Wake its screen (Windows Hello signs you in)</option></select>`;
      else if (t === "briefing") v.innerHTML = `<select class="rf-val"><option value="">Time, weather, room (no lights)</option><option value="lights"${val === "lights" ? " selected" : ""}>…and which lights are on</option></select>`;
      else if (t === "say" || t === "music" || t === "notify") v.innerHTML = `<input class="rf-val" type="text" maxlength="160" placeholder="${t === "say" ? "What Sofia says" : t === "music" ? "Song, artist or playlist" : "The message for your phone"}" value="${esc(val)}">`;
      else v.innerHTML = "";
      const rv = v.querySelector(".rf-rv"); if (rv) v.querySelector(".rf-val").addEventListener("input", (e) => { rv.textContent = e.target.value + "%"; });
      v.querySelectorAll("input,select").forEach((e) => e.addEventListener("input", rfChanged));
    };
    fill(true);
    type.addEventListener("change", () => { fill(false); rfChanged(); });
    dev.addEventListener("change", () => { if (type.value === "mode") fill(false); rfChanged(); });
    row.querySelector(".rf-x").addEventListener("click", () => { row.remove(); renumberSteps(); rfChanged(); });
    $("rf-acts").appendChild(row); renumberSteps();
  }
  // sensor trigger: device -> reading -> condition -> value, with the current reading as a hint
  function rfSensorFill(keep) {
    const sensors = rfDevices.filter((d) => Object.keys(d.readings || {}).length);
    const sd = $("rf-sdev");
    if (!keep || !sd.options.length) {
      sd.innerHTML = sensors.map((d) => `<option value="${esc(d.name)}">${esc(devLabel(d))} · ${Object.keys(d.readings).map((m) => METRIC[m].label.toLowerCase()).join(", ")}</option>`).join("") || '<option value="">No devices with readings</option>';
      if (keep && keep.sensor) sd.value = keep.sensor.trim();
    }
    const d = sensors.find((x) => x.name === sd.value) || {}; const metrics = Object.keys(d.readings || {});
    const m = $("rf-metric"), prevM = keep && keep.metric || m.value;
    m.innerHTML = metrics.map((k) => `<option value="${k}">${METRIC[k].label}</option>`).join("");
    if (metrics.includes(prevM)) m.value = prevM;
    const spec = METRIC[m.value] || METRIC.temperature, op = $("rf-op"), prevOp = keep && keep.op || op.value;
    op.innerHTML = spec.ops.map(([v, l]) => `<option value="${v}">${l}</option>`).join("");
    if (spec.ops.some((o) => o[0] === prevOp)) op.value = prevOp;
    const numeric = !!spec.unit; $("rf-thbox").classList.toggle("hidden", !numeric);
    $("rf-thunit").textContent = spec.unit; $("rf-th").step = spec.step || 1;
    const now = (d.readings || {})[m.value];
    if (numeric && keep && keep.threshold !== undefined && keep.threshold !== "") $("rf-th").value = keep.threshold;
    else if (numeric && !$("rf-th").value && now != null) $("rf-th").value = Math.round(now + (op.value === "below" ? -1 : 1) * (spec.step || 1) * 2);
    $("rf-now").textContent = now == null ? "" : `Right now: ${m.value === "motion" ? (now ? "motion" : "no motion") : m.value === "state" ? (now ? "on" : "off") : (+now.toFixed(1)) + " " + spec.unit}`;
  }
  function rfChanged() { if (rfConfirm) { rfConfirm = false; $("rf-save").textContent = "SAVE"; rfMsg(""); } }
  function rfShowTrigger() {
    const t = $("rf-trigger").value;
    $("rf-clockbox").classList.toggle("hidden", t !== "time");
    $("rf-sunbox").classList.toggle("hidden", t !== "sun");
    $("rf-sensorbox").classList.toggle("hidden", t !== "sensor");
    $("rf-phrasebox").classList.toggle("hidden", t !== "phrase");
    const cond = ["time", "sun", "sensor"].includes(t);              // days and home/away only make sense for automatic triggers
    $("rf-condbox").classList.toggle("hidden", !cond); $("rf-donum").textContent = cond ? "3" : "2";
    if (t === "sensor") rfSensorFill(null);
  }
  function openRoutineForm(r, asNew) {
    try { rfDevices = JSON.parse(native.getRoutineDevices ? native.getRoutineDevices() : "[]"); } catch (e) { rfDevices = []; }
    rfEditing = asNew ? null : (r || null); rfConfirm = false; rfMsg(""); $("rf-save").textContent = "SAVE";
    $("rf-title").textContent = r && !asNew ? "Change routine" : "New routine";
    $("rf-name").value = r ? r.name : ""; $("rf-trigger").value = r ? r.trigger : "time";
    $("rf-time").value = (r && r.trigger === "time" && r.time) || "07:00"; $("rf-phrase").value = (r && r.phrase) || "";
    $("rf-sun").value = r && r.trigger === "sun" ? (r.op || "sunset") : "sunset"; $("rf-offset").value = r && r.trigger === "sun" ? String(r.threshold || 0) : "0";
    if (![...$("rf-offset").options].some((o) => o.value === $("rf-offset").value)) $("rf-offset").value = "0";
    $("rf-presence").value = (r && r.presence) || "";
    const win = r && r.trigger === "sensor" && /-/.test(r.time || "") ? r.time.split("-") : null;
    $("rf-win").checked = !!win; if (win) { $("rf-win-a").value = win[0]; $("rf-win-b").value = win[1]; }
    $("rf-th").value = "";
    $("rf-sdev").innerHTML = "";
    rfDaysRow(r ? (r.days || []) : []); rfShowTrigger();
    if (r && r.trigger === "sensor") rfSensorFill(r);
    $("rf-acts").innerHTML = ""; ((r && r.actions && r.actions.length) ? r.actions : [{ type: "on" }]).forEach(rfAction);
    $("rf-test").classList.toggle("hidden", !rfEditing);
    $("routine-sheet").classList.remove("hidden");
  }
  function rfCollect() {
    const days = [...$("rf-days").querySelectorAll("button")].filter((b) => b.classList.contains("on")).map((b) => RF_DAYS[b.dataset.day - 1].toLowerCase());
    const actions = [...$("rf-acts").querySelectorAll(".rf-step")].map((row) => {
      const dev = row.querySelector(".rf-dev");
      return { type: row.querySelector(".rf-type").value, device: dev && !dev.classList.contains("hidden") ? dev.value : "",
        value: row.querySelector(".rf-val") ? String(row.querySelector(".rf-val").value).trim() : "" };
    });
    const t = $("rf-trigger").value;
    return { id: rfEditing ? rfEditing.id : "", name: $("rf-name").value.trim(), trigger: t, time: $("rf-time").value, phrase: $("rf-phrase").value.trim(),
      days: ["time", "sun", "sensor"].includes(t) ? days : [], actions, presence: ["time", "sun", "sensor"].includes(t) ? $("rf-presence").value : "",
      sun: $("rf-sun").value, offset: $("rf-offset").value,
      sensor: $("rf-sdev").value, metric: $("rf-metric").value, op: $("rf-op").value, threshold: $("rf-th").value,
      window: $("rf-win").checked ? `${$("rf-win-a").value}-${$("rf-win-b").value}` : "" };
  }
  function rfSave() {
    const f = rfCollect();
    if (["time", "sun", "sensor"].includes(f.trigger) && !f.days.length) return rfMsg("Pick at least one day.", true);
    if (f.trigger === "time" && !f.time) return rfMsg("Pick a time.", true);
    if (f.trigger === "phrase" && !f.phrase) return rfMsg("Type the words you'll say.", true);
    if (f.trigger === "sensor" && !f.sensor) return rfMsg("Pick the device or sensor to watch.", true);
    if (f.trigger === "sensor" && METRIC[f.metric] && METRIC[f.metric].unit && f.threshold === "") return rfMsg("Type the value to compare with.", true);
    if (!f.actions.length) return rfMsg("Add at least one step.", true);
    const bad = f.actions.find((a) => { const s = RF_STEPS.find((x) => x[0] === a.type); return (s && s[3] && !a.device) || (["say", "music", "notify"].includes(a.type) && !a.value); });
    if (bad) return rfMsg(bad.type === "say" ? "Type what Sofia should say." : bad.type === "music" ? "Type what music to play." : bad.type === "notify" ? "Type the message for your phone." : "Pick a device for each step.", true);
    if (f.actions[f.actions.length - 1].type === "wait") return rfMsg("A wait needs a step after it.", true);
    if (!f.name) f.name = f.actions.filter((a) => a.type !== "wait").map((a) => (RF_TYPES.find((t) => t[0] === a.type) || [, a.type])[1] + (a.device ? " " + a.device.trim() : "")).join(", ").slice(0, 40);
    let res = {};
    try { res = JSON.parse(native.saveRoutineForm ? native.saveRoutineForm(JSON.stringify(f), rfConfirm) : '{"status":"saved"}'); } catch (e) { res = { status: "error", error: String(e) }; }
    if (res.status === "saved") {
      $("routine-sheet").classList.add("hidden"); renderRoutines(); renderHabits(); rfToast(rfEditing ? "Routine changed" : "Routine saved");
    } else if (res.status === "needs_confirmation") {
      rfConfirm = true; $("rf-save").textContent = "SAVE ANYWAY";
      rfMsg("<b>Heads up:</b><ul>" + (res.clashes || []).map((c) => `<li>${esc(c)}</li>`).join("") + "</ul>Change it, or tap <b>Save anyway</b>.");
    } else {
      let err = res.error || "Couldn't save the routine."; try { const j = JSON.parse(err); err = j.error || err; } catch (e) {}
      rfMsg(esc(err), true);
    }
  }
  $("btn-add-routine").addEventListener("click", () => openRoutineForm(null));
  $("rf-add-act").addEventListener("click", () => { rfAction({ type: rfDevices.some((d) => d.switchable) ? "on" : "say" }); rfChanged(); });
  $("rf-trigger").addEventListener("change", () => { rfShowTrigger(); rfChanged(); });
  $("rf-sdev").addEventListener("change", () => { $("rf-th").value = ""; rfSensorFill({}); rfChanged(); });
  $("rf-metric").addEventListener("change", () => { $("rf-th").value = ""; rfSensorFill({ sensor: $("rf-sdev").value, metric: $("rf-metric").value }); rfChanged(); });
  $("rf-op").addEventListener("change", () => { rfSensorFill({ sensor: $("rf-sdev").value, metric: $("rf-metric").value, op: $("rf-op").value, threshold: $("rf-th").value }); rfChanged(); });
  ["rf-time", "rf-phrase", "rf-name", "rf-th", "rf-win", "rf-win-a", "rf-win-b", "rf-presence", "rf-sun", "rf-offset"].forEach((id) => $(id).addEventListener("input", rfChanged));
  document.querySelectorAll(".rf-quick button").forEach((b) => b.addEventListener("click", () => {
    const set = { all: [1, 2, 3, 4, 5, 6, 7], wk: [1, 2, 3, 4, 5], we: [6, 7] }[b.dataset.q];
    $("rf-days").querySelectorAll("button").forEach((d) => d.classList.toggle("on", set.includes(+d.dataset.day))); rfChanged();
  }));
  $("rf-cancel").addEventListener("click", () => $("routine-sheet").classList.add("hidden"));
  $("rf-save").addEventListener("click", rfSave);
  $("rf-test").addEventListener("click", () => { if (rfEditing && native.testRoutine) { native.testRoutine(rfEditing.id); rfToast(`Running “${rfEditing.name}”`); } });

  // ---- Settings > Smart home: direct Wi-Fi status and device keys ----
  const keyEdits = {};
  function renderLocalDevices() {
    let list = [];
    try { list = JSON.parse(native.getLocalDevices ? native.getLocalDevices() : "[]"); } catch (e) {}
    const box = $("localdevs"); box.innerHTML = list.length ? "" : '<div class="muted small" style="padding:10px 0">Devices appear here once Smart Life is linked.</div>';
    list.forEach((d) => {
      const el = document.createElement("div"); el.className = "ldev" + (d.connected ? " ok" : "");
      el.innerHTML = '<div><b></b><small class="st"></small><small class="ip"></small></div><div class="lk"><input type="password" autocomplete="off" spellcheck="false"><button class="link">ACCOUNT KEY</button></div>';
      el.querySelector("b").textContent = d.name; el.querySelector(".st").textContent = "● " + d.status; el.querySelector(".ip").textContent = d.ip;
      const inp = el.querySelector("input"); inp.placeholder = (d.custom ? "your key " : "account key ") + (d.keyEnd || "") + " · type to change";
      inp.addEventListener("input", () => { keyEdits[d.id] = inp.value.trim(); });
      const reset = el.querySelector("button"); reset.classList.toggle("hidden", !d.custom);
      reset.addEventListener("click", () => { keyEdits[d.id] = ""; inp.value = ""; inp.placeholder = "account key (after SAVE)"; reset.classList.add("hidden"); });
      box.appendChild(el);
    });
  }

  function openSettingsTab(name) { openSettings(false); showTab(name); }
  function showTab(name) {
    document.querySelectorAll(".tab").forEach((t) => t.classList.toggle("on", t.dataset.tab === name));
    document.querySelectorAll(".tabpage").forEach((p) => p.classList.toggle("hidden", p.dataset.page !== name));
  }
  document.querySelectorAll(".tab").forEach((t) => t.addEventListener("click", () => showTab(t.dataset.tab)));
  function saveSettings() {
    native.saveSettings(JSON.stringify({
      aiProvider: $("f-ai").value, claudeModel: $("f-claude-model").value,
      providers: readProviders().map((p) => ({ id: p.id, name: p.name, baseUrl: p.baseUrl, model: p.model, key: p.key, priceIn: p.priceIn, priceOut: p.priceOut })),
      persona: $("f-persona").value, replyLength: $("f-length").value, humour: $("f-humour").value, customPersona: $("f-custom-persona").value,
      voiceName: $("f-voice").value, speechRate: Number($("f-rate").value), speechPitch: Number($("f-pitch").value),
      localKeys: Object.keys(keyEdits).length ? { ...keyEdits } : undefined,
      memoryAuto: $("f-mem-auto").checked, habitTips: $("f-habit-tips").checked, summaryTime: $("f-summary").value,
      facePass: $("f-face-pass").value, newFacePass: $("f-new-pass").value,
      mailUser: $("f-mail-user").value, mailPass: $("f-mail-pass").value,
      claudeKey: $("f-claude").value, tuyaId: $("f-tuya-id").value, tuyaSecret: $("f-tuya-secret").value, userTitle: $("f-title").value,
      tuyaRegion: $("f-region").value, speechLang: $("f-lang").value, homeAddress: $("f-home").value.trim(), localAi: $("f-local").value, wakeEnabled: $("f-wake").checked, listenBackground: $("f-listen-bg").checked, tabControl: $("f-tab-control").checked, pcLink: $("f-pc-link").checked, conversationMinutes: Math.max(0, Number($("f-conv").value) || 0), wakeThreshold: Number($("f-thr").value),
      presenceEnabled: $("f-presence").checked, privacyMode: $("f-privacy").checked, previewEnabled: $("f-preview").checked, visitorAsk: $("f-visitor-ask").checked, visitorsMayUse: $("f-visitor-use").checked, awaySeconds: Number($("f-away").value) || 120,
      heaterMaxMinutes: Number($("f-heater").value) || 120, moodCheckHours: Math.max(0, Number($("f-mood").value) || 0), ntfyTopic: $("f-topic").value, ntfyServer: $("f-server").value,
      alertsEnabled: $("f-alerts").checked, alertUnknown: $("f-al-unknown").checked, alertArrive: $("f-al-arrive").checked,
      alertHeater: $("f-al-heater").checked, alertBattery: $("f-al-battery").checked, alertReminders: $("f-al-rem").checked, mailAnnounce: $("f-al-mail").checked,
    }));
    $("f-claude").value = ""; $("f-tuya-id").value = ""; $("f-tuya-secret").value = "";
    $("settings").classList.add("hidden");
  }

  // ---------------------------------------------------------------- wiring
  $("avatar-wrap").addEventListener("click", () => (mode === "speaking" || mode === "thinking" ? native.stop() : native.talk()));
  $("btn-refresh").addEventListener("click", () => native.refreshDevices());
  $("btn-settings").addEventListener("click", () => { if (native.isLocked && native.isLocked()) { toast("Locked while the owner is away"); return; } openSettings(false); });
  $("btn-cancel").addEventListener("click", () => $("settings").classList.add("hidden"));
  $("btn-save").addEventListener("click", saveSettings);
  $("btn-test-alert").addEventListener("click", () => { native.saveSettings(JSON.stringify({ ntfyTopic: $("f-topic").value, ntfyServer: $("f-server").value, alertsEnabled: $("f-alerts").checked })); native.testAlert(); });
  $("btn-enroll").addEventListener("click", () => { const n = $("f-face-name").value.trim(); if (n) { native.enrollFace(n, $("f-face-pass").value); $("settings").classList.add("hidden"); } });
  const active = () => native.userActive();
  document.addEventListener("pointerdown", active, { passive: true });
  $("dim").addEventListener("click", active);

  clock(); setInterval(clock, 1000); requestAnimationFrame(frame); renderEnv(); applyMode();
  native.ready();

  // ---------------------------------------------------------------- desktop preview only
  function mockBridge() {
    const fire = (e, ms = 0) => setTimeout(() => window.hud.event(e), ms);
    const demo = [
      { id: "1", name: "Room light", kind: "light", category: "dj", online: true, switchable: true, on: true, brightness: 90, dimmable: true, workMode: "white" },
      { id: "2", name: "Lamp light", kind: "light", category: "dj", online: true, switchable: true, on: true, brightness: 100, dimmable: true, colour: "#ff33cc", workMode: "colour" },
      { id: "3", name: "Smart RGB", kind: "light", category: "dd", online: true, switchable: true, on: false, dimmable: true, colour: "#8844ff" },
      { id: "4", name: "Mirror light", kind: "light", category: "tdq", online: true, switchable: true, on: false },
      { id: "5", name: "Bed heater", kind: "plug", category: "cz", online: true, switchable: true, on: true, powerW: 48.3 },
      { id: "6", name: "Table switch", kind: "switch", category: "kg", online: true, switchable: true, on: true },
      { id: "7", name: "WiFi PIR Motion & T&H Sensor", kind: "motion", category: "pir", online: true, switchable: false, on: null, temperature: 29.3, humidity: 41, battery: 100, motion: true },
      { id: "8", name: "PC table power", kind: "plug", category: "cz", online: false, switchable: true, on: true },
    ];
    // synthetic camera feed
    const fc = document.createElement("canvas"); fc.width = 400; fc.height = 225; const fx = fc.getContext("2d");
    let t0 = 0;
    setInterval(() => {
      t0 += 0.08;
      const g = fx.createLinearGradient(0, 0, 0, 225); g.addColorStop(0, "#1a2a3a"); g.addColorStop(1, "#0a1016"); fx.fillStyle = g; fx.fillRect(0, 0, 400, 225);
      fx.fillStyle = "#2b3f52"; fx.fillRect(40, 120, 320, 70); fx.fillStyle = "#3a5068"; fx.beginPath(); fx.arc(300, 95, 30, 0, 7); fx.fill(); fx.fillRect(270, 125, 60, 60);
      const b64 = fc.toDataURL("image/jpeg", 0.6).split(",")[1];
      const x = 0.62 + Math.sin(t0) * 0.04;
      window.hud.frame(b64, 400, 225, false, [{ id: 1, x: x, y: 0.26, w: 0.17, h: 0.3, name: "Alex", label: "ALEX", known: true, identified: true, motion: "still", score: 0.71 }]);
    }, 160);
    return {
      ready() {
        fire({ type: "status", ai: true, home: true, cam: true, wake: true, alerts: true, battery: 87, present: true });
        fire({ type: "weather", temp: 7, feels: 5, desc: "Cloudy", place: "Reading", humidity: 93, wind: 4, windDir: "NNE", uv: 0, code: 119, sunrise: "07:29 AM", sunset: "04:09 PM",
          hours: [{ h: 15, t: 9, d: "Rain", rain: 39, code: 176 }, { h: 18, t: 7, d: "Drizzle", rain: 52, code: 266 }, { h: 21, t: 7, d: "Drizzle", rain: 66, code: 266 }, { h: 0, t: 6, d: "Clear", rain: 5, code: 113 }],
          days: [{ date: "2026-11-19", max: 9, min: 5 }, { date: "2026-11-20", max: 9, min: 4, d: "Cloudy" }, { date: "2026-11-21", max: 9, min: 2, d: "Sunny" }] });
        fire({ type: "devices", list: demo, roomTemp: 29.3, roomHumidity: 41 });
        const now = Date.now();
        fire({ type: "timeline", list: [{ t: now - 3600e3, kind: "arrive", text: "Someone arrived after 42 min" }, { t: now - 3500e3, kind: "known", text: "Alex recognised (71%)" }, { t: now - 1200e3, kind: "unknown", text: "Unknown person in view" }, { t: now - 600e3, kind: "device", text: "Room light at 90%" }, { t: now - 60e3, kind: "reminder", text: "Reminder set: call mum at 19:30" }] });
        fire({ type: "reminders", list: [{ id: "a", text: "call mum", due: now + 3600e3 }] });
        {
          const history = {}; const base = new Date();
          [[61200, 1480, 14], [38400, 900, 9], [0, 0, 0], [92100, 2300, 21], [12800, 310, 3], [47000, 1200, 11], [70500, 1650, 16]].forEach((v, i) => { const d = new Date(base); d.setDate(d.getDate() - i); history[dayKey(d)] = v; });
          fire({ type: "usage", lastIn: 4120, lastOut: 86, sessionIn: 25300, sessionOut: 610, calls: 9, history, model: "claude-opus-5-5", priceIn: 4, priceOut: 20 });
        }
        fire({ type: "heard", text: "Sofia, who's at the door? And dim the room light to 40 percent." }, 400);
        fire({ type: "reply", text: "Only you, as far as I can see. The room light is at 40 percent." }, 900);
      },
      talk() { fire({ type: "mode", mode: "listening" }); fire({ type: "mode", mode: "idle" }, 3000); },
      send(t) { fire({ type: "heard", text: t }); fire({ type: "mode", mode: "thinking" }); fire({ type: "mood", mood: "happy" }); fire({ type: "reply", text: "Preview mode: on the tablet, Claude answers here." }, 900); fire({ type: "mode", mode: "idle" }, 1000); },
      stop() { fire({ type: "mode", mode: "idle" }); },
      toggleDevice(id) { const d = demo.find((x) => x.id === id); d.on = !d.on; fire({ type: "devices", list: demo, roomTemp: 29.3, roomHumidity: 41 }, 300); },
      setBrightness(id, p) { const d = demo.find((x) => x.id === id); d.on = true; d.brightness = p; fire({ type: "devices", list: demo, roomTemp: 29.3, roomHumidity: 41 }, 300); },
      setColour() {}, refreshDevices() {}, briefing() { fire({ type: "reply", text: "Good evening. Briefing preview." }); },
      focus(m) { fire({ type: "focus", endsAt: focusEndsAt ? 0 : Date.now() + m * 60000 }); },
      getMemory() { return JSON.stringify({ facts: [{ text: "Alex has a dentist appointment on 12 March", t: Date.now() }], sessions: [{ text: "Planned the weekend", t: Date.now() }], diaryDays: 3 }); }, forgetMemory() {}, clearMemory() {},
      getVoices() { return JSON.stringify([{ name: "en-gb-x-gba", accent: "British", online: false }, { name: "en-in-x-ahp", accent: "Indian", online: true }]); }, testVoice() { toast("Preview: test voice"); },
      getRoutines() { return JSON.stringify([{ id: "arrive", name: "When I arrive", trigger: "arrive", time: "", days: [], actions: [{ type: "on", device: "Lamp light", value: "" }, { type: "on", device: "Mirror light", value: "" }], when: "When you arrive", does: "turn on Lamp light; turn on Mirror light", enabled: true }]); }, setRoutineEnabled() {}, deleteRoutine() {},
      getRoutineDevices() { return JSON.stringify([{ name: "Lamp light", kind: "light", dimmable: true, colour: true }, { name: "Mirror light", kind: "light", dimmable: true, colour: false }, { name: "Heater", kind: "plug", dimmable: false, colour: false }]); },
      saveRoutineForm(j, c) { return JSON.parse(j).actions.some((a) => a.device === "Heater") && !c ? JSON.stringify({ status: "needs_confirmation", clashes: ["It switches the Heater on automatically. Heaters left on can be a fire risk, so I need you to confirm that."] }) : '{"status":"saved"}'; }, testRoutine() {},
      deviceExtra() {}, stripEffect() {},
      deviceOption() {}, getLocalDevices() { return "[]"; },
      userActive() {}, openUrl() {}, panelRect() {}, playerRect() {}, allowMail() {}, allowCalendar() {}, tabControlStatus() { return JSON.stringify({ accessibility: false, connected: false, contacts: true, writeSettings: false, dnd: true, overlay: true }); }, allowTabControl(w) { toast("Preview: would open " + w); }, setTabControl(on) { toast("Tab control " + (on ? "on" : "off")); }, pcLinkInfo() { return JSON.stringify({ on: true, seenAgoS: 3, address: "192.168.1.50", port: 47321 }); }, pcLinkCode() { return "ABCD-EFGH-JKLM-NPQR"; }, pcLinkNewCode() { return "WXYZ-2345-6789-ABCD"; }, setPcLink(on) { toast("PC lock and wake " + (on ? "on" : "off")); }, refreshMail() {}, enrollFace(n) { toast("Preview: would learn " + n); }, forgetFace() {}, isLocked() { return false; }, testAlert() { toast("Preview: alert"); }, cancelReminder() {},
      listModels(j) { const o = JSON.parse(j); fire({ type: "models", id: o.id, list: [{ id: "demo-model-large", priceIn: 2, priceOut: 8 }, { id: "demo-model-free", priceIn: 0, priceOut: 0 }] }, 400); },
      getSettings() { return JSON.stringify({ aiProvider: "anthropic", claudeModel: "claude-opus-5-5", providers: [], hasClaudeKey: true, hasTuya: true, tuyaRegion: "eu", speechLang: "en-IN", wakeEnabled: true, wakeThreshold: 0.5, presenceEnabled: true, previewEnabled: true, awaySeconds: 120, heaterMaxMinutes: 120, ntfyTopic: "your-ntfy-topic", ntfyServer: "https://ntfy.sh", alertsEnabled: true, alertUnknown: true, alertHeater: true, alertBattery: true, alertReminders: true, onArrive: ["Room light"], onLeave: ["Room light", "Bed heater"], faces: ["Alex"] }); },
      saveSettings() { toast("Settings saved (preview)"); },
    };
  }
})();

// ---- Siri-style voice orb. Three soft colour lobes inside a glass circle; their size and wobble follow the
// microphone level Sofia reports while listening, so you can see your voice is reaching her.
(function siriOrb() {
  const cv = document.getElementById("siri"); if (!cv) return;
  const g = cv.getContext("2d"), W = cv.width, R = W / 2;
  const wrap = document.getElementById("avatar-wrap");
  const lobes = [
    { c: [0, 220, 255],  sp: 1.3, ph: 0.0 },
    { c: [255, 60, 200], sp: -1.0, ph: 2.1 },
    { c: [90, 110, 255], sp: 0.8, ph: 4.2 },
    { c: [60, 255, 190], sp: -1.6, ph: 1.0 },
  ];
  let lvl = 0, t = 0, last = performance.now();
  function frame(now) {
    const dt = Math.min(0.05, (now - last) / 1000); last = now;
    const listening = wrap.classList.contains("listening"), thinking = wrap.classList.contains("thinking");
    if (!listening && !thinking) { lvl = 0; window.__micLevel = 0; requestAnimationFrame(frame); return; }
    const target = listening ? (window.__micLevel || 0) : 0.15;
    lvl += (target - lvl) * (target > lvl ? 0.45 : 0.12);          // quick attack, gentle release
    window.__micLevel = (window.__micLevel || 0) * 0.92;            // fade if the level stops arriving
    t += dt * (1 + lvl * 3) * (thinking ? 2.2 : 1);
    g.clearRect(0, 0, W, W);
    // glass body
    const base = g.createRadialGradient(R, R * 0.8, R * 0.1, R, R, R * 0.92);
    base.addColorStop(0, "rgba(20,30,60,0.9)"); base.addColorStop(1, "rgba(5,8,20,0.95)");
    g.beginPath(); g.arc(R, R, R * 0.9, 0, Math.PI * 2); g.fillStyle = base; g.fill();
    g.save(); g.beginPath(); g.arc(R, R, R * 0.88, 0, Math.PI * 2); g.clip();
    g.globalCompositeOperation = "lighter";
    for (const L of lobes) {
      const a = t * L.sp + L.ph;
      const off = R * (0.18 + 0.22 * lvl) * (1 + 0.3 * Math.sin(t * 2.3 + L.ph));
      const x = R + Math.cos(a) * off, y = R + Math.sin(a * 1.2) * off;
      const r = R * (0.35 + 0.55 * lvl + 0.06 * Math.sin(t * 3 + L.ph));
      const gr = g.createRadialGradient(x, y, 0, x, y, r);
      gr.addColorStop(0, `rgba(${L.c},${0.55 + 0.4 * lvl})`); gr.addColorStop(1, `rgba(${L.c},0)`);
      g.fillStyle = gr; g.beginPath(); g.arc(x, y, r, 0, Math.PI * 2); g.fill();
    }
    g.restore();
    // rim + highlight
    g.globalCompositeOperation = "source-over";
    g.beginPath(); g.arc(R, R, R * 0.9, 0, Math.PI * 2);
    g.strokeStyle = `rgba(160,230,255,${0.35 + 0.5 * lvl})`; g.lineWidth = 2 + 3 * lvl; g.stroke();
    const hi = g.createLinearGradient(0, R * 0.2, 0, R);
    hi.addColorStop(0, "rgba(255,255,255,0.22)"); hi.addColorStop(1, "rgba(255,255,255,0)");
    g.beginPath(); g.ellipse(R, R * 0.55, R * 0.55, R * 0.3, 0, 0, Math.PI * 2); g.fillStyle = hi; g.fill();
    requestAnimationFrame(frame);
  }
  requestAnimationFrame(frame);
})();

// ---- music spectrum over the docked player: real levels from the Tab's sound output when Android allows it,
// otherwise a gentle made-up dance so the strip never looks dead while music plays.
// Styles (Settings > General, or tap the spectrum to cycle): bars, mirror, centre, wave, dots, off.
(function spectrum() {
  const cv = document.getElementById("spectrum"); if (!cv) return;
  const g = cv.getContext("2d");
  const STYLES = { bars: "Glossy bars", mirror: "Mirror", centre: "Centre burst", wave: "Liquid wave", dots: "LED dots", off: "Off" };
  const KEYS = Object.keys(STYLES);
  // palettes: hue at the left end and how far it turns across (the light strip uses the same)
  const PALETTES = { aurora: [190, 110, "Aurora"], rainbow: [0, 300, "Rainbow"], fire: [0, 50, "Fire"], ocean: [170, 75, "Ocean"],
    forest: [80, 80, "Forest"], sunset: [290, 110, "Sunset"], ice: [180, 40, "Ice"], candy: [300, 80, "Candy"] };
  const PKEYS = Object.keys(PALETTES);
  let style = "bars", pal = "aurora";
  try { const s = localStorage.getItem("sofia.vizStyle"); if (s && STYLES[s]) style = s; } catch (e) {}
  try { const p = localStorage.getItem("sofia.vizPalette"); if (p && PALETTES[p]) pal = p; } catch (e) {}
  const tellSofia = () => { try { if (window.Android && window.Android.setVizStyle) window.Android.setVizStyle(style, PALETTES[pal][0], PALETTES[pal][1]); } catch (e) {} };
  function setStyle(s) {
    if (!STYLES[s]) return; style = s;
    try { localStorage.setItem("sofia.vizStyle", s); } catch (e) {}
    const sel = document.getElementById("f-viz"); if (sel) sel.value = s;
    tellSofia();
  }
  function setPalette(p) {
    if (!PALETTES[p]) return; pal = p;
    try { localStorage.setItem("sofia.vizPalette", p); } catch (e) {}
    const sel = document.getElementById("f-viz-pal"); if (sel) sel.value = p;
    tellSofia();
  }
  tellSofia();
  window.setSpectrumStyle = setStyle;
  const sel = document.getElementById("f-viz");
  if (sel) { sel.value = style; sel.addEventListener("change", () => setStyle(sel.value)); }
  const psel = document.getElementById("f-viz-pal");
  if (psel) { psel.value = pal; psel.addEventListener("change", () => setPalette(psel.value)); }
  // swipe left = next style, swipe right = previous, a tap = next ("Off" is left to Settings); swipe up / down = colours
  const SHOWN = KEYS.filter((s) => s !== "off");
  let downX = null, downY = 0, downAt = 0;
  cv.addEventListener("pointerdown", (e) => { downX = e.clientX; downY = e.clientY; downAt = performance.now(); try { cv.setPointerCapture(e.pointerId); } catch (_) {} });
  cv.addEventListener("pointercancel", () => { downX = null; });
  cv.addEventListener("pointerup", (e) => {
    if (downX === null) return;
    const dx = e.clientX - downX, dy = e.clientY - downY, quick = performance.now() - downAt < 600; downX = null;
    let step = 0;
    if (Math.abs(dy) > 30 && Math.abs(dy) > Math.abs(dx) * 1.2) {                 // up = next palette, down = previous
      const pi = Math.max(0, PKEYS.indexOf(pal)), ps = dy < 0 ? 1 : -1;
      setPalette(PKEYS[(pi + ps + PKEYS.length) % PKEYS.length]);
      const tt = document.getElementById("toast");
      if (tt) { tt.textContent = "Spectrum colours: " + PALETTES[pal][2]; tt.classList.remove("hidden"); clearTimeout(cv._tt); cv._tt = setTimeout(() => tt.classList.add("hidden"), 2000); }
      return;
    }
    if (Math.abs(dx) > 40 && Math.abs(dx) > Math.abs(dy) * 1.2) step = dx < 0 ? 1 : -1;
    else if (Math.abs(dx) < 12 && Math.abs(dy) < 12 && quick) step = 1;
    if (!step) return;
    const i = Math.max(0, SHOWN.indexOf(style));
    setStyle(SHOWN[(i + step + SHOWN.length) % SHOWN.length]);
    cv.animate([{ transform: `translateX(${step * -24}px)`, opacity: 0.3 }, { transform: "translateX(0)", opacity: 1 }], { duration: 260, easing: "ease-out" });
    const tt = document.getElementById("toast");
    if (tt) { tt.textContent = "Spectrum: " + STYLES[style]; tt.classList.remove("hidden"); clearTimeout(cv._tt); cv._tt = setTimeout(() => tt.classList.add("hidden"), 2000); }
  });

  const N = 32, cur = new Float32Array(N), peak = new Float32Array(N);
  let t = 0, last = performance.now();
  const hueOf = (i) => (PALETTES[pal][0] + (i / N) * PALETTES[pal][1]) % 360;   // along the palette
  function rr(x, y, w, h, r) { g.beginPath(); if (g.roundRect) g.roundRect(x, y, w, h, r); else g.rect(x, y, w, h); }

  function glossyBar(x, y, w, h, hue, k) {
    const r = Math.min(w / 2, 5 * k);
    const gr = g.createLinearGradient(0, y, 0, y + h);
    gr.addColorStop(0, `hsla(${hue},100%,72%,0.80)`); gr.addColorStop(1, `hsla(${hue},100%,55%,0.30)`);
    g.fillStyle = gr; rr(x, y, w, h, r); g.fill();
    g.fillStyle = "rgba(255,255,255,0.28)"; rr(x + w * 0.12, y + 1.5 * k, w * 0.28, Math.max(0, h - 3 * k), r); g.fill();
  }

  const draw = {
    bars(W, H, k) {
      const pad = 10 * k, base = H * 0.78, slot = (W - pad * 2) / N, bw = slot * 0.62;
      for (let i = 0; i < N; i++) {
        const x = pad + i * slot + (slot - bw) / 2, h = Math.max(3 * k, cur[i] * (base - 6 * k)), hue = hueOf(i);
        glossyBar(x, base - h, bw, h, hue, k);
        const rh = h * 0.35, rg = g.createLinearGradient(0, base + 2 * k, 0, base + 2 * k + rh);
        rg.addColorStop(0, `hsla(${hue},100%,65%,0.22)`); rg.addColorStop(1, `hsla(${hue},100%,65%,0)`);
        g.fillStyle = rg; g.fillRect(x, base + 2 * k, bw, rh);
        g.fillStyle = `hsla(${hue},100%,85%,0.9)`;
        g.fillRect(x, base - Math.max(3 * k, peak[i] * (base - 6 * k)) - 4 * k, bw, 2 * k);
      }
    },
    mirror(W, H, k) {
      const pad = 10 * k, mid = H / 2, slot = (W - pad * 2) / N, bw = slot * 0.62;
      for (let i = 0; i < N; i++) {
        const x = pad + i * slot + (slot - bw) / 2, h = Math.max(2 * k, cur[i] * (mid - 4 * k));
        glossyBar(x, mid - h, bw, h * 2, hueOf(i), k);
      }
      g.fillStyle = "rgba(200,240,255,0.35)"; g.fillRect(pad, mid - 0.5 * k, W - pad * 2, 1 * k);
    },
    centre(W, H, k) {                                                   // bass in the middle, treble out to both sides
      const pad = 10 * k, base = H * 0.86, half = (W - pad * 2) / 2, slot = half / N, bw = slot * 0.6, cx = W / 2;
      for (let i = 0; i < N; i++) {
        const h = Math.max(3 * k, cur[i] * (base - 6 * k)), hue = hueOf(i);
        glossyBar(cx + i * slot + (slot - bw) / 2, base - h, bw, h, hue, k);
        glossyBar(cx - (i + 1) * slot + (slot - bw) / 2, base - h, bw, h, hue, k);
      }
    },
    wave(W, H, k) {
      const pad = 6 * k, base = H * 0.92;
      const layers = [{ s: 1.0, a: 0.55, o: 0 }, { s: 0.7, a: 0.35, o: 1.3 }];
      for (const L of layers) {
        const pts = [];
        for (let i = 0; i < N; i++) {
          const wob = 0.04 * Math.sin(t * 2 + i * 0.7 + L.o);
          pts.push([pad + (i / (N - 1)) * (W - pad * 2), base - Math.max(0, cur[i] * L.s + wob) * (base - 8 * k)]);
        }
        g.beginPath(); g.moveTo(pad, base); g.lineTo(pts[0][0], pts[0][1]);
        for (let i = 1; i < N; i++) { const [x0, y0] = pts[i - 1], [x1, y1] = pts[i]; g.quadraticCurveTo(x0, y0, (x0 + x1) / 2, (y0 + y1) / 2); }
        g.lineTo(pts[N - 1][0], pts[N - 1][1]); g.lineTo(W - pad, base); g.closePath();
        const gr = g.createLinearGradient(0, 0, W, 0);
        gr.addColorStop(0, `hsla(${hueOf(0)},100%,65%,${L.a})`); gr.addColorStop(0.5, `hsla(${hueOf(N / 2)},100%,70%,${L.a})`); gr.addColorStop(1, `hsla(${hueOf(N)},100%,68%,${L.a})`);
        g.fillStyle = gr; g.fill();
        g.strokeStyle = `rgba(230,250,255,${L.a})`; g.lineWidth = 1.5 * k; g.stroke();
      }
    },
    dots(W, H, k) {
      const pad = 10 * k, rows = 9, slot = (W - pad * 2) / N, cell = (H - 10 * k) / rows, d = Math.min(slot * 0.62, cell * 0.72);
      for (let i = 0; i < N; i++) {
        const lit = Math.round(cur[i] * rows), top = Math.round(peak[i] * rows), x = pad + i * slot + slot / 2, hue = hueOf(i);
        for (let r = 0; r < rows; r++) {
          const y = H - 5 * k - (r + 0.5) * cell, on = r < lit || r === top - 1;
          g.fillStyle = on ? `hsla(${hue},100%,${62 + r * 3}%,0.85)` : "rgba(140,200,255,0.07)";
          g.beginPath(); g.arc(x, y, d / 2, 0, Math.PI * 2); g.fill();
          if (on) { g.fillStyle = "rgba(255,255,255,0.35)"; g.beginPath(); g.arc(x - d * 0.15, y - d * 0.15, d * 0.16, 0, Math.PI * 2); g.fill(); }
        }
      }
    },
  };

  function frame(now) {
    const dt = Math.min(0.05, (now - last) / 1000); last = now; t += dt;
    const R = window.__spectrumRect;
    if (!R || style === "off") { cv.classList.remove("on"); requestAnimationFrame(frame); return; }
    const k = window.devicePixelRatio || 1;
    if (!cv.classList.contains("on") || cv.dataset.r !== JSON.stringify(R)) {
      cv.dataset.r = JSON.stringify(R);
      Object.assign(cv.style, { left: R.left + "px", top: R.top + "px", width: R.width + "px", height: R.height + "px" });
      cv.width = Math.round(R.width * k); cv.height = Math.round(R.height * k);
      cv.classList.add("on");
    }
    const live = window.__spectrumLive && window.__bands && now - (window.__bandsAt || 0) < 600;
    for (let i = 0; i < N; i++) {
      let v;
      if (live) v = window.__bands[i] || 0;
      else v = 0.18 + 0.16 * Math.sin(t * 2.1 + i * 0.55) + 0.12 * Math.sin(t * 3.7 - i * 0.9) + 0.08 * Math.sin(t * 6.3 + i * 1.7);
      cur[i] += (Math.max(0, v) - cur[i]) * (v > cur[i] ? 0.6 : 0.18);
      peak[i] = Math.max(cur[i], peak[i] - dt * 0.35);
    }
    g.clearRect(0, 0, cv.width, cv.height);
    draw[style](cv.width, cv.height, k);
    requestAnimationFrame(frame);
  }
  requestAnimationFrame(frame);
})();
