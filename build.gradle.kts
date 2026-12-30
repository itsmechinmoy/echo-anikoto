plugins {
    id("dev.brahmkshatriya.echo.wasm") version "1.0.0"
}

echoExtensionRepo {
    packageId = "dev.brahmkshatriya.echo.extension.anikoto"
    version = "1.0.0"
    versionCode = 1
    minEchoVersion = "0.1.0"

    author("itsmechinmoy", "https://github.com/itsmechinmoy")
    repoUrl = "https://github.com/itsmechinmoy/echo-anikoto"
    license = "GPL-3.0"

    extension("anikoto") {
        name = "Anikoto"
        description = "Watch subbed and dubbed anime from Anikoto with multi-server streams and AniSkip support."
        icon = "icon.png"
        tags("video", "anime")

        permissions {
            // Multiple mirror domains, MegaPlay/Mewcdn hosts, CDNs, mapper, wsrv.nl, AniZip, and AniSkip.
            http("*")
        }
    }
}
