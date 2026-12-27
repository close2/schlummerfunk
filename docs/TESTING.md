# Testing a night

Do this **while an adult is near the child anyway**. Until version 1.0 do not rely on this app alone.

## Preparation

1. Install the same APK on both phones, choose the roles, pair them.
2. On both phones open **Check before the night** and work through the list. On Samsung phones the items about
   sleeping apps and automatic restart matter most.
3. Test the alarm on the parent phone.

## Combinations

Test the Pixel and the Samsung in both roles. The parent phone **unplugged, lying still, with the screen off** is the hardest case.

| # | Baby phone | Parent phone | Network |
|---|---|---|---|
| 1 | Pixel, charging | Samsung, unplugged, screen off | same Wi-Fi |
| 2 | Samsung, charging, screen off | Pixel, unplugged, screen off | same Wi-Fi |
| 3 | Samsung, charging, night screen | Pixel, charging, night screen | same Wi-Fi |
| 4 | any | any, Wi-Fi off | baby on Wi-Fi, parent on mobile data |

## Short tests (about 20 minutes)

| Do this | Expected |
|---|---|
| Speak quietly next to the baby phone | heard after less than a second |
| Switch off Wi-Fi on the baby phone (no SIM) | warning after 10 s, alarm after 30 s |
| Switch it on again | connected and quiet within 30 s |
| Switch off Wi-Fi on the parent phone (with mobile data) | changes to "direct" or "relayed", no alarm if faster than 30 s |
| Switch the internet router off, Wi-Fi stays on | sound continues |
| Put one phone into a network that blocks UDP (many guest and company networks), without a relay | "emergency path" within 10 s, sound about a second late, no alarm; back to normal in another network, about 10 s after the connection works |
| Flight mode on the parent phone, then on the baby phone | the alarm names the phone that has no network |
| Stop the server | sound continues, "Server not reachable" |
| Call the baby phone | alarm "microphone is not working"; sound returns after the call |
| Call the parent phone | the call works; sound returns after the call |
| Unplug the baby phone | alarm "no longer charging" |
| Hold "Hold to talk" (the first time it asks for the microphone, then press again) | the bar shows your voice, the baby phone plays it even if its media volume is 0 |
| Press "Stop" on the baby phone first | parent phone chimes softly for about 20 s, no alarm |
| Start only the parent phone | after a minute a soft chime, no alarm |
| Swipe the app away on the baby phone | sound continues |
| Swipe the app away on the parent phone | sound continues |
| Restart the baby phone | alarm on the parent phone, "Tap to resume" on the baby phone after unlocking |
| "Force stop" on the baby phone (app settings) | alarm on the parent phone |
| Restart the parent phone while monitoring and do not unlock it | it chimes until somebody looks |
| Play a soothing sound with "Alerts only", wait a minute, then speak loudly next to the baby phone | silent during the sound, rings when you speak |
| Test the call from the baby phone ("Call or message somebody") | the room is heard well there, the other person hardly on the baby phone |
| Tap with a finger nail next to the baby phone, once every few seconds | no alert. Crying (a recording) alerts after some seconds, loud crying sooner |
| "No noise alerts until the baby sleeps", then noise | no alert; it ends after 5 quiet minutes. Switch off Wi-Fi during the pause: the alarm rings as always |
| Night light from the parent phone, baby phone with the app open | the screen glows red and comes up slowly; no light if the app is not on the screen, and the parent phone says so |
| Watch the picture for some minutes, then cover and uncover the camera, and switch to another camera app on the baby phone | a picture that stands still is covered with a hint, and returns by itself |
| Open `https://<server>/watch` on a computer and a TV, scan the code with the baby phone | picture and sound; the parent phone goes on undisturbed; the baby phone shows the browser |
| Smart home: MQTT or webhook, then noise | the state changes in Home Assistant within a second or two |
| Turn the media volume of the parent phone to zero | a soft chime after about 10 s, "Turn up" on the screen |
| Connect and disconnect Bluetooth headphones on the parent phone | a soft chime, the screen names them; afterwards the speaker plays again |
| Incoming phone call on each phone | afterwards the sound works again, or an alarm rings |
| `adb shell am kill` or a memory-hungry game on the parent phone | monitoring returns by itself within 2 minutes, or a notification chimes |
| "Force stop" on the parent phone | **nothing happens.** Android also removes the watchdog alarm. Only the user can do this |
| Kill the parent process as the system would (below) | the app returns by itself and rings |
| Parent phone with Bluetooth headphones, then cause an alarm | alarm comes from the phone, too |
| "Do not disturb" on the parent phone, then cause an alarm | alarm sounds, except with "total silence" |

```sh
adb shell run-as monster.hexe.schlummerfunk.debug sh -c 'kill -9 $(pidof monster.hexe.schlummerfunk.debug:monitor)'
adb shell dumpsys deviceidle force-idle      # doze at once; undo: adb shell dumpsys deviceidle unforce
```

## The night

Let it run for 10 hours. In the morning, on **both** phones: Settings → **Share technical report**. Note the battery level at the start and at the end.

**Passed** if every interruption either healed within 30 seconds or rang.

In the report of the parent phone search for `connection`, `tick failed`, `watchdog`, `service created`.
Every 5 minutes there is a line with route, delay and lost packets.

## iPhone

The iPhone app has not run on a phone yet. With one iPhone only, start with the [test phone](../tools/testphone): a page in a browser
that plays the other phone. Before a night, go through
[what still has to be tried](../ios/README.md#what-still-has-to-be-tried) in this order, with the phones next to each other:

1. Pair an iPhone with an Android phone, once in each role. Both must show the same six digits.
2. Baby phone iPhone: the level on the parent phone follows a whisper. Lock the iPhone and wait five minutes: still does.
3. Parent phone iPhone: lock it, wait five minutes, make noise at the baby phone. Then switch the baby phone to flight mode:
   the warning and then the alarm must come, also with the iPhone's silent switch on.
4. Swipe the app away on the parent iPhone while it is watching: about a minute later a message must ring.
5. Call the baby iPhone from a third phone and hang up: the parent phone is told about the microphone, and the sound comes back afterwards.
6. Share the technical report from the settings after anything unexpected.
