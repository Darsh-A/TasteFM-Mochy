plugins {
    id("com.android.application")
}

android {
    namespace = "com.mochyy.pack.lastfm"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mochyy.pack.lastfm"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        resources {
            excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module")
        }
    }
}

dependencies {
    implementation(project(":core"))
    compileOnly(project(":mochy-api"))
    implementation("com.github.realidkroo.mochypck:bridge:main-SNAPSHOT")
}
