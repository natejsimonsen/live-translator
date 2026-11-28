# Live Translator (English ↔ Ukrainian)

Two parts:

- `server/`: runs on the Mac mini. A stdlib-only Python HTTP server in front of Ollama (`gemma4:12b`). It keeps the last 12 messages per chat as context and caches translations.
  - `./install.sh` installs a launchd agent (`dev.nate.translator`) wrapped in `caffeinate` so the Mac stays awake.
  - Settings live in `config.json` (token, model, `my_gender`, `their_gender`). After editing, run `launchctl kickstart -k gui/$(id -u)/dev.nate.translator`.
  - Logs go to `server/logs/server.log`.
- `android/`: Kotlin accessibility service for Google Messages, with no AndroidX dependencies.
  - Draws the English over each Ukrainian bubble (and quoted reply), tracking scrolls frame by frame.
  - A small **UA** badge beside each bubble shows the original Ukrainian; tap **EN** to switch back.
  - A **UK** circle over the emoji button translates your typed English into Ukrainian; **↶** undoes it. Nothing is ever sent for you: you press Send yourself.
  - Only active in the chat whose title matches the Contact setting.

Build and install:

```sh
cd android && ./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n dev.nate.translator/.MainActivity \
  --es url http://100.117.42.14:8787 --es token "$(python3 -c "import json;print(json.load(open('../server/config.json'))['token'])")"
```

Debugging layout changes after a Messages update: turn on the app's Debug switch, then run `adb logcat -s Translator:D Translator-tree:D`. This dumps the accessibility tree that `ChatReader.kt` parses.
