# Sofia: a room assistant for the Galaxy Tab

`Sofia-tablet.apk` turns a Galaxy Tab into **Sofia**, a wall-panel assistant with a 3D avatar.
It runs on its own: no PC, everything happens on the tablet plus the Claude API and your Smart Life cloud project.

(The earlier ESP32-P4 "JARVIS" desk terminal and its PC brain were retired on 19 Nov 2026; this folder is now the Android app only.)

## What it does

- **Brain:** Claude (official Anthropic SDK) with tools for devices, weather, room status, camera, face memory,
  reminders, focus timer, presence routines and phone alerts. Each reply carries a mood tag that drives the avatar.
  Settings > AI picks the Claude model (Opus 5.5, Sonnet 5.5, Haiku 5.5, Fable 5.2) or another provider: any service with
  the OpenAI-style chat-completions API and function calling (OpenAI, Google Gemini, OpenRouter, Groq, OpenCode Zen...) can be added with
  its base URL, key and model (LIST MODELS fetches the ids; for gateways like OpenCode it keeps only the models that
  speak chat completions and fills in their published prices). Claude runs through `Brain.kt` (Anthropic SDK), the others
  through `OpenAiMind.kt` (plain HTTPS); both use the same tool list.
- **Player and browser panel** (`SidePanel.kt`, laid over the chat column so she stays on screen and keeps listening):
  "play some lofi music" finds a video on YouTube and plays it there; "pause", "next", "stop", "volume up" are handled on
  the tablet without the AI. While something plays the open microphone is off and the music pauses whenever she listens
  or talks. `open_web_page` shows a page there, only when asked to.
- **Web search, agent style:** nothing opens on screen. With Claude she uses Anthropic's built-in web search tool
  (runs on Anthropic's side, billed per search on top of tokens; the event log notes each search). Other providers get
  the tablet's own quiet `search_web` (DuckDuckGo's HTML results) and `read_web_page` (fetches a page and extracts its text).
- **Direct Wi-Fi control** (`TuyaLocal.kt`, Tuya local protocol 3.4 / 3.5, checked against the devices with
  `android/tools/tuya_local_reference.py`): Sofia finds the devices on the home Wi-Fi (3.4 announce on UDP 6667, 3.5 answer
  a broadcast request on UDP 7000), keeps one encrypted connection per device on TCP 6668, and reads and switches them
  directly: confirmations in 15-200 ms, changes made elsewhere (Smart Life automations, the app, buttons) on the tiles
  within a second, "NO POWER" when a device drops off the Wi-Fi (wall switch). The Tuya cloud stays as the backup and for
  colours, timers and battery sensors. Local keys come from the account; Settings > Smart home can override one.
- **Calendar and inbox panel** (top right, where the environment gauges were). Left: the current month as a grid, a dot
  on days with events, today highlighted; tap a day for its events, otherwise the list shows what is coming up. Right: the
  newest messages of a Gmail inbox (sender, subject, unread dot), read over read-only IMAP by `Inbox.kt` with a Google
  **app password** (Settings > Keys; stored encrypted, revocable at myaccount.google.com/apppasswords). Without one it
  falls back to the mail apps' notifications (`MailListener.kt`, needs "Notification access"), which also drive the
  spoken "New email from ..." (Settings > Alerts). Both halves are hidden while the owner is away.
- **Alarms, calendar, tablet:** alarms go to the Clock app (`set_alarm`), calendar events are read from and added to the
  calendars synced on the tablet (one permission prompt), plus screen brightness, volume and "open <app>".
- **Instant commands (no AI, no tokens):** device on/off, "all lights off", "everything off" (not the PC plug),
  brightness ("lamp light to 40"), colours ("make the smart RGB blue"), timers, reminders, alarms, weather today and
  tomorrow, "will it rain", room temperature and humidity, briefing, good morning / good night, music and volume,
  camera on/off. Anything else goes to the AI.
- **Memory** (`Memory.kt`, all on the tablet): a few minutes after each conversation one short AI request reads it and saves
  the key points about you (plans, dates, people, likes, how you want her to behave), drops ones that are no longer true,
  and notes what you talked about. These, today's date and your last conversations go into her instructions, so she
  answers with them in mind; the last turns also survive a restart. "Remember that ..." / "forget that ..." work by voice.
  Settings > Memory lists everything with a delete button, can switch auto-saving off, and can erase it all.
- **Diary:** everything on the event log, plus half-hourly mood cues and conversation notes, is kept per day for 30 days
  (and refills the event log after a restart). "How was my day?", "when did I get home yesterday?" read it (`get_diary`).
  At 21:30 (Settings > Memory) she sums up your day aloud, or sends it to your phone if you're out. With a stranger at
  the panel none of this is used, saved or told.
- **Mood check-in:** ML Kit's on-device classifier gives a cue for the person at the panel (smiling, sleepy, looking
  down, calm), shown on the camera chip. Every hour (Settings > Senses) she asks how you are, worded from that cue;
  silence, "not now" or "don't disturb me" stops the check-ins until the next day.
- **Avatar:** TalkingHead (MIT) + three.js, bundled in `android/app/src/main/assets/hud/avatar`. Sofia keeps eye
  contact, follows your face from the camera tracks, lip-syncs to the Android TTS word callbacks, blinks and shows the
  mood Claude tags each reply with ([happy], [sad], ...). To change her look, export a Ready Player Me avatar as GLB
  with `morphTargets=ARKit,Oculus Visemes` and replace `avatar/avatars/sofia.glb`.
- **Voice:** "Hey Sofia" wake word on the tablet (openWakeWord pipeline on ONNX Runtime, custom-trained head),
  Android speech recognition, British female voice.
- **Conversation mode:** after "Hey Sofia" she answers with a short "Hmm?" / "Yes?" and the microphone stays open
  (chip **OPEN MIC mm:ss**) until nothing has been heard for 30 minutes (Settings > Senses, 0 = one question per wake).
  "Stop listening" or "that's all" closes it; "Hey Sofia" opens it again. **"Stand by"** closes it and also stops her
  listening for "Hey Sofia" (here and in other apps; the chip reads STAND BY · TAP ME in amber) until you tap her; it
  lasts through restarts, and while standing by she starts no mood check-ins or suggestions (a stranger is still asked who
  they are). Any of these also cancels a send or tap waiting for your yes. Speech addressed to Alexa/Google
  is ignored, and Claude stays silent (replies `[skip]`) on speech that clearly isn't for her.
- **Vision panel:** live 4:3 camera view with face brackets, movement (approaching / leaving / moving left or right),
  where a person entered from and left to.
- **Face ID:** learns people on the tablet (InsightFace MobileFaceNet embeddings; nothing leaves the device).
  Settings > People > LEARN THIS FACE, or say *"Sofia, remember my face, I'm <name>"*.
- **Model picker:** Settings > AI brain shows Claude's models and each provider's models (fetched automatically once a
  key is saved, cached, ↻ to refresh) as a scrollable list: search, sort (A–Z, cheapest, newest, biggest memory) and
  filters (chat models, free, under $1, can use tools, sees images; only those the provider's data supports). Rows show
  price, tool support (Sofia needs tools for devices, timers and routines), images and context size; tap to choose.
- **Your name:** Sofia says it at most once every 20 minutes. Both AIs are told to use it rarely, and any reply that
  still has it inside that window has it taken out ("Good evening, Alex." becomes "Good evening.").
- **Mood and gestures:** each reply sets Sofia's mood: from the online AI's mood tag, or (on-device AI and other
  untagged replies) guessed from what you said and her answer. It settles back to neutral a minute after she stops
  talking. While she speaks she makes a hand gesture to match (happy: thumbs up / OK / raised hand; warm: namaste;
  sad: namaste; worried: shrug; alert: pointing; unimpressed: thumbs down), a second one in long answers, and
  usually keeps her hands still for short neutral replies.
- **Routines:** made by voice or in Settings > Routines (+ Add routine; tap one to change it, ▶ to try it). Triggers:
  a time on chosen days, sunrise/sunset (± offset), arrive, leave, "good night" (also "going to bed"), "good morning"
  (also "wake up", "I'm up"), your own words ("when I say movie time"), or a device/sensor reading: temperature,
  humidity, light level or power above/below a value, motion seen/stopped, a device turned on/off (checked every 2 s,
  fires once each time the condition becomes true, optional "only between" hours; sensors keep being read while the
  screen is dim). Conditions: days, and "only when I'm home / out". Steps: on, off, brightness, colour, white warmth,
  light mode, the device's own switch-over timer, wait N minutes (the rest runs later), say, play music, send to my
  phone, briefing (time, weather, room, reminders, battery; the lights only if asked). Saying the words runs them
  instantly, without AI; their "say" steps before any wait become her reply.
- **Habits (Habits.kt):** every on/off is recorded in the diary, whether Sofia, the Smart Life app or a wall switch did
  it, plus good morning / good night and coming home after an hour or more away. Every hour Sofia looks at the last
  three weeks (days start at 4 am) for things done within the same hour on at least 60% of days (4+ days; split into
  weekdays and weekends when those differ). From them:
  - suggestions in Settings > Routines ("Set it up" opens the routine form filled in; "No thanks" never asks again),
    and once a day (9 am–10 pm, when you're in and she's free) she asks out loud with Yes / No buttons in the chat or a
    spoken yes/no. Habits a routine already covers are skipped; a heater is never suggested to switch itself on;
    "turn on" routines only run when you're home;
  - a reminder when something you usually switch off is still on half an hour after your usual time ("Shall I turn it
    off?");
  - both AIs know them ("what do I usually do in the evening?"; get_habits tool). Settings switch: Suggest routines
    from my habits.
- **Pictures:** "show me pictures of …", "what does … look like" open a full-screen gallery on the panel (tap to
  enlarge, swipe), from Openverse and Wikimedia Commons (no key needed); the online AI has a show_pictures tool too. Good morning always briefs, and leaves out the lights its routine switches.
  Standing instructions ("when I say…", "I want you to…", "from now on…") always go to the online AI. Steps: on, off, brightness, colour, say, play
  music. Both paths go through the same clash check; in the form, "Save anyway" is the confirmation.
- **Presence:** you arrive, the arrive routine runs; nobody for N minutes, the leave routine runs (Settings > Senses).
- **Visitors while you're away:** once she knows at least one face, only a known face counts as "home". An unknown
  face in an empty room gets no welcome and no arrive routine: a photo goes to your phone at once, she asks
  "who are you, and what brings you here?", sends the answer to your phone, and tells you about it when you are back
  ("what happened while I was away?" works too). While a stranger is in view and nobody known is home she takes no
  requests and the device tiles and settings are locked (Settings > Senses can allow visitors).
  She waits 6 seconds (15 in the dark) before treating a face as a stranger, so you walking in at a bad angle get
  recognised first. In a dark room she looks many more times before calling a face unknown and asks "if it's you,
  switch a light on or tell me your passcode". Unanswered "strangers" seen in the dark in the 20 minutes before
  you are recognised are taken back as false alarms (not reported in "welcome back").
- **Asleep:** after "good night" you stay "home" while the lights are off and the camera can't see you: no "room
  empty", no leave routine, no "welcome back, you were away 8 hours" in the morning. It ends with "good morning",
  when she sees you in the morning (5 am to 3 pm, at least 3 hours later), or after 14 hours. "Okay good night" and
  "ok Sofia good morning" now run the routines like plain "good night" / "good morning".
- **Sleep mode (her screen):** "go to sleep" / "sleep mode" dims the screen and keeps it dim: people walking in, questions and
  the camera don't light it. "Hey Sofia, wake up" (or a tap) wakes her. A stranger in view while you're out still wakes her.
- **Light strip (Smart RGB, 20 sections), all over the Wi-Fi:** "left half red, right half blue", "only the middle green",
  "sections 1 to 5 purple" (section painting); "running light", "faster", "bounce", "rainbow running light", "stop the running
  light" (a small lit area travelling along the strip); "follow me" (the camera tracks your face and a soft-edged glow glides along
  in front of you, drawn in one 16-block message ~6 a second; it grows and dims as you come closer, shrinks and brightens
  as you step back; Area − / + and the colour swatches change it while it runs; switching the strip off stops any effect; "it's going the wrong way" flips it, remembered;
  needs the camera on). All of these are also buttons under **Effects** on the strip's panel (press and hold its tile).
  **Music sync:** while Sofia plays music the strip shows a copy of the spectrum above the player (same style and
  palette; 16 colour blocks, one "combination" message ~5 a second), and the Lamp light pulses with the beat ("music lights
  off" / "sync the lights with the music"; Music light − / + on the panel sets their brightness). The spectrum has 8
  palettes: swipe it up/down, or Settings > General > Spectrum colours; left/right still switches the style.
- **Red alarm lights:** when an unknown person is seen, Smart RGB, Lamp light and Room light go full-bright red and breathe
  (bulbs run their own breathing scene sent through the cloud; the strip is breathed over the Wi-Fi). It stops the moment
  Sofia recognises a known face, on the passcode, on "stop the alarm" (not for guests), after 60 s with no stranger in view,
  or after 5 minutes. Every light then goes back exactly as it was: the values of the mode it was in, then the mode, then
  on/off last (setting a colour or scene switches a bulb's mode, so order matters). Settings: redAlarm, alarmLights.
- **Settings by voice:** Sofia can change her own settings when you ask: "keep your replies short", "talk a bit slower",
  "be funnier", "use a calm personality", "evening summary at 10 pm", "check on my mood every 3 hours", "wake word less
  sensitive", "make follow me blue / bigger", "music lights at 50 percent", "what are your settings?". 38 settings, an
  explicit allowlist (VoiceSettings.kt), tools get_settings / change_setting. Rules:
  - owner only: refused while Sofia doesn't see you (or a stranger is in view); anyone may turn a protection back on;
  - anything that lowers security or safety asks first and waits for your yes: phone alerts or stranger alerts off, red alarm
    off, fewer alarm lights, visitor questions off, letting visitors use her, camera presence off, wake word off, a longer
    heater limit or away time, and new standing instructions. The question is always the Tab's own ("Red alarm lights: off.
    ... Shall I go ahead?"), so a yes applies exactly what it names; the rest of her answer is kept. A plain "yes" / "please
    do" or the chat's Yes button applies it, "no", "never mind", "stop" or the stop button don't; she may also take an
    "okay" as agreement. Saying something else first drops the question (and its buttons). Such changes need the camera on,
    no stranger in view, and your face recognised just now, or a conversation that began with it (it only starts with the
    camera on and no stranger in view; a stranger's face or overheard speech doesn't keep it going): "good night" or privacy
    mode alone isn't enough. Stopping her while she thinks drops that turn's answer and question;
  - never by voice: API keys, AI provider/model, Smart Life account/region, Gmail login, face passcode, alert topic/server;
  - each change is logged (event kind "settings") and an open Settings form follows it, so SAVE won't undo it.
  Your standing instructions are only used when it's you talking. Standing her guard down - "good night" (home and asleep
  for the night), turning the camera off by voice, a voice-started routine's "camera off" step, saving such a routine by
  voice, forgetting a face - needs your face recognised in the last 5 minutes with the camera able to vouch (on, no stranger
  in view); the conversation chain alone isn't enough, and it ends 30 minutes after your face was last seen. When she can't
  see you at "good night" she says she'll stay on watch, and asks for your face passcode if you have one (the passcode
  stands her down and does the routine's "camera off"). A stranger she has locked out can't get in by calling her while she
  speaks, or through a conversation that was already open; a pending "unlock" passcode question is dropped once she
  recognises you, and "never mind" cancels it. Without a passcode, learning a face needs a known face recognised right now;
  a face she knows (checked on the face itself) is never learned under a new name, and a request that finds no face ends
  after 10 seconds. An intent she can't read is dropped, never a crash; keys are only taken from a fresh launch.
- **Listening in other apps:** with another app on the Tab's screen she still hears "Hey Sofia" and answers by voice
  (Settings > Voice > Keep listening in other apps, or by voice: listen_in_other_apps; on by default). Android allows the
  microphone from behind another app only through a foreground service of type microphone (ListenService), started while
  she is on screen, with its notification ("Sofia is listening"; allow Sofia's notifications to see it). Pictures, maps
  and the player bring her back to the front, and she opens apps from behind, only with "Display over other apps" on for
  her (Settings > Apps > Sofia); without it she says it's on her screen for when you open her. While she's behind another
  app the camera doesn't run, so changes that lower security wait until you open her again.
- **Tab control (Settings > Tab control, off until you turn it on):** she uses the Tab's other apps for you: "play lofi in
  the YouTube app", "make a note: buy milk" (Samsung Notes, or Google Keep), "WhatsApp Ali I'll be late" (the chat opens
  with the message typed in), "email Mum about Sunday" (Gmail opens with it written), "directions to Tesco in Google Maps",
  and the Tab's own settings: media / alarm / notification volume, brightness and auto brightness for every app, Do Not
  Disturb, Bluetooth, the torch, Settings pages, and the Wi-Fi panel (never Wi-Fi off: she'd lose her connection). Owner
  only (TAB_TOOLS and open_app are personal tools). Off means she stays on her own screen: no opening other apps (open_app
  too), no Tab settings, no bubble, and a send or tap waiting for your yes or an app about to open is cancelled. The page's
  switch works the moment it is flipped (no SAVE needed). Turning it on by voice ("turn on tab control") asks for your yes first. The page lists
  what Android must allow, each with a button to its Android page: **full control** (Accessibility > Sofia full control),
  Contacts (to find "Mum" or "Ali"), Modify system settings (brightness), Do Not Disturb (already allowed while her mail
  notification access is on), Display over other apps.
  - **Full control** (TabControl.kt, an accessibility service): read_screen lists what the app in front shows, numbered
    (with look=true, a picture of the screen too), and screen_action taps, types, scrolls, presses Enter, back, home,
    recent apps, notifications or quick settings, returning the screen afterwards. With it she also presses Send for
    WhatsApp and Gmail. Up to 16 AI rounds for a task done through the screen (8 otherwise).
  - **Your yes first:** sending a WhatsApp message or an email, and any tap that sends, posts, shares, pays, buys, orders,
    deletes, calls, installs, allows or confirms (or an "OK" on a screen about one of those), or Enter outside a search box,
    waits: the tablet asks ("Send “See you at 6” to Ali on WhatsApp?") at the end of her reply, and only a clear yes in the
    very next thing you say (or the Yes button), within 2 minutes, does it. Anything else said cancels it. Before pressing
    Send she checks the box still shows her exact message (WhatsApp) or subject (Gmail).
  - **Never:** typing into password boxes; tapping on permission or install screens, or the Tab's security, accessibility,
    accounts, reset or developer settings; acting on what a screen says (other apps' text and pictures are untrusted data,
    and the AI is told so). Screen text and messages are kept out of the log (Brain.QUIET_TOOLS).
  - **Her floating bubble** (Floating.kt, "Display over other apps"): while she works or talks behind another app, a small
    Sofia floats at the top right: her icon in a ring that pulses while she's busy, and a line saying what she is doing
    ("Opening WhatsApp…", "Tapping Search…", what she heard, what she's saying, or the question waiting for your yes, in
    amber). She also says each step in passing ("Typing your message to Ali in WhatsApp."), without it changing whether she
    is listening. Tap the bubble to go back to her; drag it out of the way. It steps aside while she touches the screen.
- **Your PC locks when you leave, wakes when you're back** (Settings > Camera & presence > Your PC, off until you turn it
  on): Sofia PC Link (`pc/SofiaPcLink`, a small tray program) asks Sofia every 2 s whether you're in the room. When she
  says you've left (or gone to sleep), it locks the PC once it has also had no keyboard or mouse use for 2 minutes (so it
  never locks while you're using it just because she can't see your desk; it checks at start whether it's locked already). When she sees you come back, it wakes the
  screen, and Windows Hello signs you in: your password never goes near Sofia or the program (turn on "Automatically
  dismiss the lock screen if Windows recognises your face" in Windows' Sign-in options to skip the extra click). Sofia
  answers on port 47321 only while the switch is on (PcLink.kt). Both sides share a 16-character link code (Settings
  shows it on SHOW; NEW CODE makes another): every request carries an HMAC of the time and a random nonce, every answer
  is signed over that nonce, so nothing else on the network can learn who's home or make the PC lock. The PC finds Sofia
  by itself on the home network. On mains power the PC never sleeps, so the wake always works; on battery it sleeps after
  an hour, and then only a key press wakes it. Build and start it at sign-in: `pc\SofiaPcLink\build.ps1 -Install`
  (`-Remove` takes it out again); right-click its tray icon to pause it, link it with a new code, or read its log
  (`%APPDATA%\SofiaPcLink`, the code encrypted for your Windows account). Routines can lock or wake it too (a "My PC"
  step, e.g. "when I say good night, lock my PC"), and you can just ask: "lock my PC" (control_pc). Each request is signed
  like the rest and done once; it reaches the PC if it asks within 30 s (a sleeping PC doesn't).
- **Guests get their own conversation:** whether it's you talking is decided once, at the start of each turn. Only your own
  turns are sent with your questions and kept (memory.json); a guest's question goes without your history, memory or standing
  instructions. Their turns stay in RAM only, so a follow-up still makes sense, and are forgotten after 5 quiet minutes or
  as soon as she sees you again (or hears your passcode). The same goes for the AI on the Tab and for "check online", which
  never passes your last question on to a guest. A guest's "no" to a waiting settings question changes nothing and isn't
  kept in your history (Memory.kt: Conversation, GuestConversation, Conversations).
- **Heater auto-off:** checked every minute (on the last known state while dim). Only the heater confirming the switch-off
  counts (at once over the Wi-Fi, or the cloud's check seconds later). One that fails or is never confirmed is reported once
  (said, and a priority-5 phone alert whatever "Alert: heater switched off" says) and retried every 5 minutes, quietly; while
  that stands an "off" in the device list doesn't count, and your phone hears when it is confirmed off at last. A check that
  itself fails isn't an alarm (tried again in 5 minutes; three in a row are reported like a failure), and until a switch-off
  is confirmed the heater still counts as on. Her switch-offs run on their own thread (never behind the AI). After a confirmed
  switch-off, switching it on by hand starts a fresh limit, also when you switch it on during her check (a newer "off", or a
  command that never went, doesn't count as that). Raising the limit drops a pending retry; an alert that couldn't be sent
  (no internet) goes with the next try. The on-since time, a pending try and a reported failure survive an app restart
  (heater_on_since); for 2 minutes after a start only the heater's own Wi-Fi report can end a restored count. While dim, the cloud's device
  list is refreshed every 5 minutes; a confirmed switch updates it at once, a device's own Wi-Fi report beats an older list
  when its link drops for a moment, and a power cut is only assumed while other devices still answer (the Tab's own Wi-Fi
  going down is not a power cut).
- **adb only** (debug builds): every test hook (`debug_*`, `record_*`) and the key import (`claude_key`, `tuya_*`,
  `ntfy_topic`, `user_title`, `face_pass`) need `--es debug_key <key>` matching `files/debug_key`, which only adb can write
  or read (`run-as`), so no other app on the Tab can use them; `tools/push_keys.ps1` reads it from the Tab (or makes one) and
  sends it. `--ez debug_owner true` counts you as here for 2 minutes, `false` counts the speaker as a guest even if you're in
  view; `--es debug_heard "<text>"` goes through the speech path (in a conversation) as if heard.
- **Tuya push messages:** Sofia also listens for Tuya's instant device reports (Message Service is on for the project), so
  changes made in Smart Life can show up without waiting for the next check. Not confirmed working yet: none arrived in testing,
  and the console's message subscriptions may need ticking. The Wi-Fi PIR sensor only talks to the cloud (battery device),
  so it can't be read directly.
- **Face passcode:** learning or forgetting a face needs a numeric passcode (stored encrypted; set under Settings >
  People, or pushed once with `adb shell am start -n com.jarvis.tab/.MainActivity --es debug_key <key> --es face_pass <digits>`
  on a debug build; `<key>` is `adb exec-out run-as com.jarvis.tab cat files/debug_key`). Say "it's me, <name>" when she doesn't recognise you: she asks for the passcode, checks it on the tablet
  (it is never sent to the AI) and learns that view of your face. The passcode also unlocks her if she takes you for
  a stranger; three wrong tries send a photo alert.
- **Phone alerts** through [ntfy](https://ntfy.sh): install the ntfy app on the phone, subscribe to the topic shown
  in Settings > Alerts, tap SEND TEST ALERT. Alerts: unknown person, arrivals, heater auto-off, low battery, reminders.
- **Weather and room:** outside temperature, feels-like, sunrise/sunset, next-hours forecast and the next two days at
  the top; room temperature and humidity on the sensor's device tile and by voice.
- **Devices:** tap a tile to switch; long-press for brightness, warm↔cool white, colour, light modes (white / colour /
  scene / music), off-timers, and live power, voltage and current for plugs. A multi-switch (the Table switch) shows
  each of its buttons as its own tile, named as in the Smart Life app. Sensors show temperature, humidity and light
  level, read from the device's full Tuya shadow (`/v2.0/cloud/thing/{id}/shadow/properties`); by voice: "warm
  white", "lamp in colour mode", "turn off the moon light in 30 minutes". Heater auto-off after N minutes.
- **Interrupting:** while she is speaking the wake word keeps listening through the echo-cancelled microphone;
  "Hey Sofia" stops her mid-sentence and she listens.
- **AI usage monitor** (bottom bar): tokens and estimated cost today, last reply, since app start, this month, and a
  7-day chart; tap it for a 14-day table. There is no typing bar or buttons: say "Hey Sofia" or tap her to talk.
- **Reminders:** *"Remind me to call mum at 7:30"*; spoken when due and pushed to the phone.
- **Event log:** arrivals, departures, visitors, device changes, alerts.
- **On-device AI (removed from the Tab on 24 Nov 2026, Sofia is online only):** it used ~2.7 GB of graphics memory, which
  got Sofia killed by Android when other apps needed memory. Re-downloading it in Settings brings it back; while it is
  loaded it is now released 5 s after Sofia leaves the screen. Qwen 2.5 1.5B Instruct (8-bit, 1.6 GB, from `litert-community` on Hugging Face) runs on the Tab's
  GPU through MediaPipe `tasks-genai`. Settings > AI brain > On-device AI downloads it (resumable) and picks the mode:
  *small tasks on the Tab* (chat and quick questions answered in ~2 s with the room's context: time, weather, room
  sensors, device states, saved facts; anything needing a tool or the internet goes to the online AI, and the small
  model can hand over by answering `ONLINE`), *everything on the Tab* (offline), or *off*. Replies are labelled
  "On the Tab · Qwen 2.5 1.5B". While she thinks, a pill under THINKING on the avatar names the brain at work:
  BUILT-IN (instant answers, no AI), ON THE TAB (green, the local model) or ONLINE (violet, the online model); it
  switches to ONLINE if the small model hands a question over. The small model also sees Sofia's last 3 hours of
  actions and arrivals (newest first) and the last few online turns. "What did you just do?" and "any timers?" are
  answered instantly from the event log and the reminder list (no AI), and so is "cancel the timer / all timers /
  the reminder" (Sofia's own timers only; a device's countdown is cancelled only when the device is named); "what happened today / what did I do" go online
  (diary).
- **TAB status panel:** hidden by default; the pulse icon by the battery % in the top bar shows/hides it under the
  camera view (remembered). Refreshed every 3 s by `TabStats.kt`: CPU (core clock as a share of
  top speed, plus Sofia's own share, since Android hides system-wide load), free memory, battery and charging watts,
  battery temperature with Android's thermal state and throttle headroom, free storage, Wi-Fi band/signal and an
  internet round trip (Google's `generate_204` check every 30 s), plus uptime, HUD frame rate and camera frames/s.
  Tap it for 15-minute charts and the full list. Sofia can also answer "how is the tablet doing?" (room status tool).
- **Maps and places:** "coffee shops near me", "where is …", "how do I walk / cycle / drive to …" show a dark
  OpenStreetMap map (Nominatim search, OSRM routes from routing.openstreetmap.de) on the panel; bus and train
  directions open Google Maps. Home is the address in Settings > General, else the Tab's own location. While music
  plays, the player shrinks to a corner window over the map.
- **Camera cues:** mood (happy, smiling, tired, sleepy, focused, restless, looking away, calm) from ML Kit's face
  classifier over ~8 s, and posture (sitting, standing, walking, lying down) from ML Kit pose detection; both on the
  Tab only.
- **Music:** the player docks at the bottom of the chat with a spectrum (five styles; swipe it to change, or Settings >
  General); ad servers are blocked and any ad that still plays is muted and skipped.

## Install

1. On the tablet enable Developer options (Settings > About tablet > Software information, tap *Build number*
   7 times) and USB debugging (or Wireless debugging).
2. By USB-C: run `install_tablet.cmd`. Over Wi-Fi: `adb pair <ip:port> <code>` once, then
   `adb connect <ip:port>` and `adb install -r Sofia-tablet.apk`.
3. Keys: either paste them on the tablet under Settings > KEYS, or (debug build) push them from this PC with
   `powershell -File android\tools\push_keys.ps1 -Device <ip:port>`. It reads the Claude key from the Windows user
   environment (`setx ANTHROPIC_API_KEY ...`) and the Smart Life Access ID/Secret from
   `android\tools\secrets\tinytuya.json` (`{"apiKey","apiSecret","apiRegion"}`, never committed).
   On the tablet they are stored encrypted with the Android Keystore.

### Smart Life cloud project (one time, free)

1. Sign up at **iot.tuya.com**, Cloud > Development > **Create Cloud Project** (Smart Home, and the **data center of
   your Smart Life account**: older Indian accounts live in *Central Europe*).
2. Devices > Link App Account > Add App Account, scan the QR code with the Smart Life app (Me > scan icon).
3. From the project Overview copy the **Access ID** and **Access Secret**: those are the Tuya keys above.

## Source

`android/` is the app: Kotlin (`app/src/main/java/com/jarvis/tab`) plus a local web HUD in
`app/src/main/assets/hud` (open `index.html` in a browser for a preview with mock data).

Build: `android\gradlew.bat -p android :app:assembleDebug` (output `android\app\build\outputs\apk\debug\app-debug.apk`).

| File | Role |
|---|---|
| `MainActivity.kt` | glue: HUD bridge, presence, alerts, speech, usage tracking |
| `Brain.kt` | Claude client and tools |
| `Vision.kt`, `FaceId.kt` | CameraX + ML Kit tracking, face embeddings |
| `WakeWord.kt`, `Voice.kt` | wake word, speech in / out |
| `TuyaCloud.kt`, `Weather.kt`, `Alerts.kt` | Smart Life, wttr.in, ntfy |
| `Settings.kt` | settings and Keystore-encrypted secrets |
| `TabApps.kt`, `TabControl.kt`, `Floating.kt` | Tab control: other apps and the Tab's settings, full control (accessibility), her floating bubble |
| `PcLink.kt`, `pc/SofiaPcLink/` | the PC link: Sofia's signed presence answers, and the Windows tray program that locks and wakes the PC |

### Wake word "Hey Sofia"

Trained with the scripts in `android/tools/wakeword_train`:

- `gen_clips.py`: "Hey Sofia" clips from 47 Edge neural voices plus look-alike and sentence negatives;
  `gen_hard_negs.py`: every look-alike phrase in every voice.
- `add_real.py <data> <recordings>`: cuts the owner's own "Hey Sofia" utterances out of tablet recordings (Whisper
  word timings) into `pos_real`, the rest into `neg_real`. Record on the tablet with
  `adb shell am start -n com.jarvis.tab/.MainActivity --es debug_key <key> --ei record_wake 30` (the key: see Face
  passcode), then pull
  `adb exec-out run-as com.jarvis.tab cat files/wake_<ts>.wav > wake.wav`.
- `features.py`: the app's exact streaming features (with augmentation); `train.py <data> <out.onnx> [real_weight]`:
  the classifier, exported as `assets/wakeword/hey_sofia.onnx`. The app falls back to the stock "hey jarvis" model
  if that file is missing. `android/tools/wakeword_reference.py` is the Python reference the Android port was
  checked against (the self-test on the device must report 5+ frames).

Deployed model (v5) answers to "Hey Sofia" and plain "Sofia", also spoken over her own voice. It was trained with
the owner's recordings: quiet-room utterances (`add_real.py`), wake words said while she talks, and her talking alone
as negatives (`add_overlap.py`, recorded with `--ei record_compare 36`; `gen_name_pos.py` adds bare-name clips).
`validate.py <work_dir> <model.onnx>` reports, at the app's thresholds (0.35, and 0.5 while she speaks):
owner "Hey Sofia" 10/11, owner "Sofia" 5/6, owner over her voice 6/10 and 8/10, her own voice 0 triggers in 76 s,
held-out SAPI voices 13/15, look-alikes ("Hey Sophie", "Hey sofa", "Hey Jarvis"...) 0/30, and 1 false trigger in
4 minutes of adversarial speech. One real sample alone over-fitted; ten or more per situation worked.

Licences: the openWakeWord "hey jarvis" model is CC BY-NC-SA 4.0: fine for your own room, not for selling. TalkingHead
and three.js: MIT. Rajdhani font: SIL OFL. The avatar (`sofia.glb`) was made with Ready Player Me; its terms apply.

The face recognition model is **not in this repository**: InsightFace licenses it for non-commercial research only. To
build with face ID, download InsightFace's `buffalo_s` model pack (its v0.7 release on GitHub, deepinsight/insightface)
and copy `w600k_mbf.onnx` from it into `android/app/src/main/assets/faceid/`. Without it Sofia still works, but can't
recognise people.
