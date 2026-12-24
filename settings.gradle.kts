pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "teaspoon"
include(":pdf", ":tools", ":scanner", ":photo", ":passport")
include(":shared:ui", ":shared:files", ":shared:photos", ":shared:pdfium")
