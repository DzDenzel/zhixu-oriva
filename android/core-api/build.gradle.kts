import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

// 真机联调：-PORIVA_API_BASE_URL=http://<PC局域网IP>:8080/api/v1/（兼容旧 -PPLANLOCK_API_BASE_URL）
val apiBaseUrl: String = (project.findProperty("ORIVA_API_BASE_URL") as? String)
    ?: (project.findProperty("PLANLOCK_API_BASE_URL") as? String)
    ?: "http://10.0.2.2:8080/api/v1/"

// Debug 默认保留本地 mock；Release 强制真实接口，避免发布包静默走演示数据。
val debugUseMock: Boolean = ((project.findProperty("ORIVA_USE_MOCK") as? String)
    ?: (project.findProperty("PLANLOCK_USE_MOCK") as? String))
    ?.toBooleanStrictOrNull() ?: true

android {
    namespace = "com.oriva.core.api"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "USE_MOCK", "$debugUseMock")
            buildConfigField("String", "API_BASE_URL", "\"$apiBaseUrl\"")
        }
        release {
            buildConfigField("boolean", "USE_MOCK", "false")
            buildConfigField("String", "API_BASE_URL", "\"\"")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(libs.androidx.datastore.preferences)
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp.logging)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
}
