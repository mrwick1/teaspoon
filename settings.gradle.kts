pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "teaspoon"
include(":pdf", ":scanner", ":photo", ":passport", ":magnifier")
include(":shared:ui", ":shared:files", ":shared:photos", ":shared:scan", ":shared:pdfium")
