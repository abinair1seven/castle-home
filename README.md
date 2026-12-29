# Castle Home

A castle home screen for Google TV, built for a TCL 75Q750G. It is an Android app that shows a web page (`src/www/index.html`) full screen.

## Remote control

- Left and Right move along the app row, and OK opens the app.
- Up reaches the Wi-Fi, Inputs and Settings icons.
- Down goes to Continue watching, then the Library, then the Greenhouse.

## Build and install

Run `sh build.sh` on a Mac with the Android SDK (platform 34, build-tools 34, command-line tools) and Android Studio. It writes `Castle Home.apk`.

    adb -s <tv-address>:5555 install -r "Castle Home.apk"

The build needs `signing.jks` in this folder and its password in the macOS Keychain (service `castle-home-signing`, account `signing.jks`). The key is not in this repo. An update signed with a different key will not install over the current app.

## Weather location

The app finds the TV's rough location from its internet connection, using GeoJS, and checks again once a day. It gets the weather from Open-Meteo. Neither service needs an account. A VPN or some internet providers can make the location wrong. To set it yourself, send a latitude and longitude:

    adb -s <tv-address>:5555 shell am start -n app.tvhome.hogwarts/.MainActivity --es wxplace "51.50,-0.12"

Send `auto` in place of the numbers to go back to automatic.
