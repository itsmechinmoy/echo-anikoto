![](assets/icon.png)
# Echo Anikoto Extension

An extension for [Echo](https://github.com/brahmkshatriya/echo) to watch subbed and dubbed anime from [Anikoto](https://anikototv.bz) with multi-server streams and AniSkip support.

Based on [yuzono/anime-extensions](https://github.com/yuzono/anime-extensions/tree/master/src/en/anikoto).

## Development
Built with the [Echo extension template](https://github.com/brahmkshatriya/echo-extension-template)
as a Kotlin/Wasm package (`.ewasm`). Requires JDK 21.

```bash
./gradlew wasmWasiWasmtimeTest echoCheck echoPackage
```
The package is written to `build/echo/`.
