import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Lizimh"
    versionCode = 0
    contentWarning = ContentWarning.NSFW

    source {
        name = "栗子漫画"
        lang = "zh"
        baseUrl = "https://lizimh.com/"
        versionId = 1
    }
}
