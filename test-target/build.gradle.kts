plugins { id("com.android.application") }
val applicationServiceTarget = providers.gradleProperty("hukoriApplicationServiceTarget").orNull == "true"
android {
 namespace = "com.hewei.hukori.target"; compileSdk { version = release(37) { minorApiLevel = 2 } }
 defaultConfig {
  applicationId = if (applicationServiceTarget) "com.hewei.hukori.appservices.target" else "com.hewei.hukori.target"
  minSdk = 26; targetSdk = 37; versionCode = 1; versionName = "0.1"
  manifestPlaceholders["hukoriFixtureApplication"] = if (applicationServiceTarget) "com.hewei.hukori.target.appservices.HukoriServiceFixture" else "android.app.Application"
  manifestPlaceholders["hukoriServiceFixtureEnabled"] = applicationServiceTarget.toString()
  manifestPlaceholders["hukoriGeneralTargetEnabled"] = (!applicationServiceTarget).toString()
 }
 buildTypes.getByName("release"){isMinifyEnabled=false;signingConfig=signingConfigs.getByName("debug")}
 compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
}
