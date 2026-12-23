pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "teaspoon"
include(":pdf")
include(":shared:ui", ":shared:pdfium")
