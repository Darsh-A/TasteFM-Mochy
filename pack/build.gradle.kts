plugins {
    id("com.android.application")
}

android {
    namespace = "com.tastefm.pack"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tastefm.pack"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "1.1.3"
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
    implementation(project(":mochy-bridge"))
}
