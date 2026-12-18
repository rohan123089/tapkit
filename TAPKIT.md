# Tapkit

Tapkit is a fork of [TagMacro](https://github.com/Unpiloted0852/TagMacro) by Unpiloted0852
(GPL-3.0-or-later; this fork stays GPL-3.0-or-later). Everything TagMacro does still works.

## Added in Tapkit
- **Toggle macros**: first tap runs the ON actions, next tap runs the OFF actions and stops any
  Pomodoro still counting down. Templates: Study mode, Pomodoro, Do Not Disturb on/off.
- **Pomodoro action** (focus / short break / long break / rounds) with notifications, vibration,
  optional spoken cues and a Stop button.
- **Show a notification** action.
- **Make sure I have an alarm**: adds a morning alarm only if no alarm is due soon, so nightly use never piles up duplicates.
- **Check my calendar**: reads tomorrow (or today) from the phone's calendars, flags exams, early starts and other
  keywords you choose, and shows and optionally speaks the summary. Needs Calendar permission; nothing leaves the phone.
- **Bubble menu**: a tag opens a small bubble of buttons, each running one of your other macros.
- **Album tags**: Tags tab > Add record > Album (Mixtape). A plain link tag, so it works on iPhone and Android
  without the app. The link pattern is in Settings.
- **Goodnight** template: calendar check, alarm check, silent ringer and alarms-only Do Not Disturb. Tap again in the
  morning to undo; a forgotten morning tap resets itself after 14 hours.
- **Home-screen widget**: four one-tap buttons; toggles light up while ON.
- **One tag for iPhone and Android**: tags start with an https link (iPhones read it, Android hands it
  to the app), followed by the trigger code. Host `docs/` (GitHub Pages) at the URL in
  `AppInfo.LANDING_URL`; keep `tagHost` / `tagPath` in `app/build.gradle.kts` in step with it.
- New look: paper and ink, serif titles, sticker cards, animated screen changes.

## Build
Push to GitHub: the Build workflow publishes `Tapkit.apk` on the "latest" release.
Or open the folder in Android Studio and press Run.
