plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "io.github.infusionset.twiistoff"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.github.infusionset.twiistoff"
        minSdk = 28
        targetSdk = 35
        // The public repo's release workflow writes these into gradle.properties when a vX.Y.Z tag is pushed there;
        // builds without them (this repo, local checkouts) report "dev".
        versionCode = (project.findProperty("twiistoffVersionCode") as String?)?.toInt() ?: 1
        versionName = (project.findProperty("twiistoffVersionName") as String?) ?: "dev"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.navigation.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.rx3)

    // BLE: same library family the official Twiist app is observed to use (RxAndroidBle 3.x line).
    implementation(libs.rxandroidble)
    implementation(libs.rxjava)
    implementation(libs.rxandroid)

    implementation(libs.timber)

    testImplementation(libs.junit)
}
