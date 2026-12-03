import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

plugins {
 id("com.android.application")
 id("org.jetbrains.kotlin.android")
 id("org.jetbrains.kotlin.plugin.compose")
}
// Generate all launcher densities directly from the approved, tracked source PNG.
// This avoids manually uploading icon sizes and works in GitHub CI and local builds.
val iconSource = rootProject.file("124fb2eb-6472-4c4d-b558-d30eabd54953.png")
val iconResourceRoot = layout.buildDirectory.dir("generated/switchnest-icons/res")
val generateSwitchNestIcons = tasks.register("generateSwitchNestIcons") {
 inputs.file(iconSource)
 outputs.dir(iconResourceRoot)
 doLast {
  val source = ImageIO.read(iconSource) ?: error("Cannot decode approved SwitchNest app icon")
  require(source.width >= 192 && source.height >= 192) { "SwitchNest icon must be at least 192x192" }
  val root = iconResourceRoot.get().asFile
  fun writePng(folder: String, name: String, size: Int, inset: Int = 0) {
   val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
   val graphics = image.createGraphics()
   graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
   graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
   graphics.drawImage(source, inset, inset, size - 2*inset, size - 2*inset, null)
   graphics.dispose()
   val dir = root.resolve(folder)
   dir.mkdirs()
   check(ImageIO.write(image, "png", dir.resolve(name))) { "Cannot encode launcher icon" }
  }
  mapOf("mdpi" to 48, "hdpi" to 72, "xhdpi" to 96, "xxhdpi" to 144, "xxxhdpi" to 192).forEach { (density,size) ->
   writePng("mipmap-$density", "ic_launcher.png", size)
   writePng("mipmap-$density", "ic_launcher_round.png", size)
  }
  // Adaptive icons keep the entire approved design within the system's safe center.
  writePng("drawable-nodpi", "switchnest_launcher_foreground.png", 432, 56)
  val adaptive = """<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/switchnest_icon_background"/>
    <foreground android:drawable="@drawable/switchnest_launcher_foreground"/>
  </adaptive-icon>"""
  val adaptiveDir = root.resolve("mipmap-anydpi-v26")
  adaptiveDir.mkdirs()
  adaptiveDir.resolve("ic_launcher.xml").writeText(adaptive)
  adaptiveDir.resolve("ic_launcher_round.xml").writeText(adaptive)
  val valuesDir = root.resolve("values")
  valuesDir.mkdirs()
  valuesDir.resolve("switchnest_icon_colors.xml").writeText("""<resources><color name="switchnest_icon_background">#0C111B</color></resources>""")
 }
}

android {
 namespace = "com.switchnest.android"
 compileSdk = 35
 defaultConfig { applicationId = "com.switchnest.android"; minSdk = 29; targetSdk = 35; versionCode = 1029; versionName = "1.0.0-Beta-stable"; buildConfigField("String", "GIT_COMMIT", "\"${System.getenv("GITHUB_SHA")?.take(7) ?: "local"}\"") }
 buildTypes { getByName("debug") { applicationIdSuffix = ".proxytest" } }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
 buildFeatures { compose = true; buildConfig = true }
 sourceSets.getByName("main").res.srcDir(iconResourceRoot)
}
dependencies {
 implementation("androidx.work:work-runtime-ktx:2.10.0")
 implementation("com.google.zxing:core:3.5.3")
    implementation("commons-net:commons-net:3.11.1")
 implementation("androidx.activity:activity-compose:1.10.1")
 implementation(platform("androidx.compose:compose-bom:2025.02.00"))
 implementation("androidx.compose.material3:material3")
 testImplementation("junit:junit:4.13.2")
}

tasks.named("preBuild") { dependsOn(generateSwitchNestIcons) }
