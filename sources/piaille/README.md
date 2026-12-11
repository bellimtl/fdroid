# Piaille

Messagerie Android de pair à pair, chiffrée de bout en bout, sans serveur central.
Chiffrement : [libsignal](https://github.com/signalapp/libsignal) (AGPL-3.0).

Licence : AGPL-3.0, voir [LICENSE](LICENSE).

## Compiler

Il faut le JDK 17 et le SDK Android 34. Indiquer le SDK dans `ANDROID_HOME`, puis :

    ./gradlew testDebugUnitTest assembleRelease

L'APK est signé avec la clé de débogage locale : sa signature diffère de celle de l'APK publié.
