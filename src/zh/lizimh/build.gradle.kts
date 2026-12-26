import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

val lizimhVersionCode = 0
val lizimhVersionName = "1.$lizimhVersionCode"

keiyoushi {
    name = "Lizimh"
    versionCode = lizimhVersionCode
    contentWarning = ContentWarning.NSFW

    source {
        name = "栗子漫画"
        lang = "zh"
        baseUrl = "https://lizimh.com/"
        versionId = 1
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            output.versionName.set(lizimhVersionName)
            output.versionCode.set(1000 + lizimhVersionCode)
        }
    }
}
