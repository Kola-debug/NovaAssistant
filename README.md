# Nova – Android Voice Assistant (Alexa-style)

Nova is a complete Android voice assistant written in Kotlin. Talk to it (or type), and it answers out loud and controls your phone.

## What it can do
| Area | Example commands |
|---|---|
| Wake word | Turn on **Hands-free**, then say "Hey Nova, what time is it" |
| Time & date | "What time is it", "What's the date", "What day is tomorrow" |
| Alarms & timers | "Set an alarm for 6:30 AM", "Set a timer for 10 minutes", "Show my alarms" |
| Reminders | "Remind me to call mom in 20 minutes", "Remind me to pay the bill at 5 PM" |
| Notes | "Take a note buy printer ink", "Read my notes", "Delete my notes" |
| Shopping list | "Add eggs and milk to my shopping list", "What's on my shopping list", "Remove eggs from my shopping list" |
| Calls & SMS | "Call John", "Call 09171234567", "Text Sarah saying I'm on my way" |
| Apps | "Open WhatsApp", "Open camera", "Open settings", "Turn on Wi-Fi", "Bluetooth" |
| Music | "Play Coldplay on Spotify", "Play relaxing music on YouTube", "Pause", "Next song", "Resume" |
| Device | "Turn on the flashlight", "Battery level", "Volume up", "Set volume to 50", "Mute" |
| Weather | "What's the weather in Manila", "Set my city to Taguig", then just "Weather" |
| Maps | "Navigate to the airport", "Coffee shops near me" |
| Knowledge | "Who is Albert Einstein", "Tell me about Saudi Arabia", "Define photosynthesis" |
| Calculator | "What is 25 times 4", "15 percent of 2000", "Square root of 144" |
| Fun | "Tell me a joke", "Flip a coin", "Roll a dice", "Random number between 1 and 100" |
| Personal | "My name is Mohammed", "What's my name" |
| Anything else | Nova offers to search the web for you |

Menu (⋮): Help, Voice speed, Change wake word, Clear chat.

## Build & install (about 15 minutes the first time)
1. Install **Android Studio** (free): https://developer.android.com/studio
2. Unzip this folder → Android Studio → **File › Open** → select the `NovaAssistant` folder.
3. Wait for **Gradle sync** to finish (it downloads what it needs – needs internet).
   If asked about the Gradle wrapper / JDK, accept the defaults (JDK 17).
4. On your phone: **Settings › About phone** → tap **Build number** 7 times →
   back to **Settings › Developer options** → turn on **USB debugging**.
5. Connect the phone by USB, pick it in the device dropdown, press **▶ Run**.

### Make an APK file to share/install
**Build › Build App Bundle(s) / APK(s) › Build APK(s)** → click **locate** →
copy `app-debug.apk` to the phone and open it (allow "Install unknown apps").

### First launch
Allow **Microphone**, **Contacts**, **Phone** and **Notifications**.
Speech recognition uses the phone's Google speech service, so the **Google app** must be installed/enabled.

### Launch with the assistant gesture (optional)
Settings › Apps › Default apps › **Digital assistant app** – on many phones Nova appears as an option
for the assist/long-press action (depends on the phone brand and Android version).

## Project structure
```
app/src/main/java/com/nova/assistant/
  MainActivity.kt      – screen, mic button, hands-free wake word, chat
  VoiceManager.kt      – speech-to-text + text-to-speech
  CommandProcessor.kt  – the "brain": all skills/commands
  Store.kt             – saves notes, lists, settings
  ReminderReceiver.kt  – reminder notifications
  Http.kt              – web requests (weather, Wikipedia)
  ChatAdapter.kt       – chat bubbles
```
Add a new skill: write a function in `CommandProcessor.kt` that returns an `AssistantReply`
(or `null` if it doesn't match), then add it to the chain in `handle()`.

## Limitations vs. Amazon Alexa
* Hands-free listening works while Nova is **open on screen** (screen stays on). Always-on listening
  with the screen off needs a foreground service plus an offline wake-word engine (e.g. Picovoice Porcupine).
* Android doesn't allow normal apps to toggle Wi-Fi/Bluetooth directly – Nova opens the control panel instead.
* Smart-home control (lights, plugs) and AI chat answers need cloud APIs/accounts and aren't included.
* Weather: Open-Meteo (free, no key). Knowledge: Wikipedia.
