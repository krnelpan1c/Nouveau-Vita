# Nouveau-Vita
A PS Vita style launcher for Android devices/handhelds featuring music and sound effects from the Vita. Works with touch, a gamepad or a keyboard.
![A screenshot of the home screen with a blue background displaying various Android apps in the PS Vita's bubble UI.](https://raw.githubusercontent.com/krnelpan1c/Nouveau-Vita/refs/heads/main/preview.webp)

## Features

### Home screen
- bubble grid interface in the Vita's 3-4-3 layout, with pages you swipe through vertically
- folders that hold up to 10 apps and zoom open from their bubble
- newly installed apps are added automatically, and uninstalled ones are removed
- shortcuts that other apps add to the home screen, such as websites from a browser*
- Vita-style status bar with clock, battery and recent apps, hidden in edit mode

### LiveArea cards
- tapping a bubble spins it open into a card with a Start button and up to 5 of the app's own shortcuts*
- each card is colored to match its app's icon
- tabs at the top of a card open its menu, the app's Android info page, and its page in the store it was installed from
- use any image from your gallery or files as a card's background, from the card's menu
- or have the menu's SteamGridDB option find a hero or header image by the app's name: official Steam artwork if there is any, otherwise the top-rated upload on SteamGridDB, which needs your own free [API key](https://www.steamgriddb.com/profile/preferences/api), set there or in Customize > Artwork. This is the only feature that goes online, and only when you choose it
- swipe left and right between the home screen and your open cards
- peel a card from its top right corner, or hold Circle/B, to close it
- leaving an app with the Home button brings you back to its card; press Home again for the home screen

### Recent apps
- up to 6 recent apps in the status bar; tap one to jump to its card
- optional [Shizuku](https://shizuku.rikka.app/) support keeps the list in sync with Android's own recents; closing a card then also swipes the app away there, and Start becomes Continue on apps that are still open

### Edit mode
- move apps and folders anywhere on the grid, including leaving gaps
- icons slide aside to make room for the one you're moving
- make a folder from an app's menu, drop more apps on it to add them, or carry an app out to remove it
- add pages, and remove empty ones
- change any app's icon to an image from your gallery or files, and restore the original at any time
- open an app's Android info page, for example to uninstall it

### Customization
- 21 gradient color themes
- support for custom photo and Android live wallpapers
- custom background music from your own audio files
- separate volume for music and sound effects
- launch animation can be turned off
- PlayStation or Xbox button icons
- custom icons and card images are cleaned up when the launcher next starts after their app or shortcut is removed

### Sound
- PS Vita system sounds and looped menu music
- background music pauses while another app is playing media, and while you're in another app

\* Needs Nouveau-Vita to be the default home app.

## Controls

| Action | Touch | Gamepad |
| --- | --- | --- |
| Move around | Swipe | D-pad or left stick |
| Open an app or folder | Tap | A |
| Switch between home and cards | Swipe left/right | L1/R1 |
| Close a card | Peel its top right corner | Hold B |
| Enter edit mode | Long-press an icon or empty space | Y |
| Go back or leave edit mode | Back | B |

In edit mode:

| Action | Touch | Gamepad |
| --- | --- | --- |
| Pick up or drop an icon | Hold and drag, or tap it and then tap where it should go | X |
| Move an icon to another page | Drag it past the top or bottom of the screen | Carry it past the top or bottom row |
| Open an icon's menu | Tap its "..." badge | Y |
| Open Customize (backgrounds, music, volume, button icons, artwork, animation) | Tap the wallpaper button in the bottom right of a page | Touch only |
| Add or remove a page | Tap + where the new page should go, or the trash can on an empty page | Touch only |

To rename a folder, open it outside edit mode and tap its name.

Buttons use Android's names. The on-screen hints in edit mode show PlayStation symbols by default: ○ is B, □ is X and △ is Y. To show Xbox letters instead, choose Customize > Button Icons > Xbox.

## Installation
1. Download the latest APK from [Releases](https://github.com/krnelpan1c/Nouveau-Vita/releases) and install it. Android 8.0 or newer is required.
2. Set Nouveau-Vita as your default home app in Android's settings.
3. Optional: to sync recent apps, install and start Shizuku, then allow Nouveau-Vita in Shizuku's list of authorized apps. The launcher never asks for this itself.

The launcher always runs in landscape.

## Building
Building needs JDK 17 and the Android SDK (API 34).

```
./gradlew assembleDebug
```

Release builds also need a signing key. Set `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD` in `local.properties` or as environment variables.
