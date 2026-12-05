import java.util.Properties

plugins { id("com.android.application") }
val localSettings = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
// 빌드 중간 파일이 외부에서 복제되는 환경에서는 로컬 전용 경로를 사용합니다.
localSettings.getProperty("DRIVER_BUILD_DIR")?.takeIf { it.isNotBlank() }?.let {
    layout.buildDirectory.set(file(it))
}
val jinjuKey = localSettings.getProperty("JINJU_BUS_API_KEY", "").trim()
android {
    namespace = "kr.ac.pbl.busdriver"
    compileSdk = 36
    defaultConfig {
        applicationId = "kr.ac.pbl.busdriver"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        buildConfigField("String", "JINJU_BUS_API_KEY", "\"" + jinjuKey.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
    }
    buildFeatures { buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies { testImplementation("junit:junit:4.13.2") }
