# JMComic Android app

The current release is JMComicApp_v4.4.1.apk. Source, offline regression tests, and the validation report are included.

## Build

    .\gradlew.bat :app:assembleRelease

Set JMCOMIC_BUILD_PYTHON or pass -Pjmcomic.buildPython=... when the build Python interpreter is not F:/Anaconda3/python.exe.

## Security

Signing credentials and private keys are intentionally excluded from version control. Copy keystore.properties.example to keystore.properties and fill in local values before building a signed release. Do not commit the copied file or the keystore.
