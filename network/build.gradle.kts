plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

android {
    namespace = "com.huson.network"
    compileSdk = 35

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    // 库按 Java 8 字节码编译，老项目（AGP 7.x）也能直接引用
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

// JitPack 构建时会设置 JITPACK=true，VERSION 为 git tag（或 commit）。
// 使用方引用：implementation("com.github.Wuqiusen:KotlinNetWork:<tag>")
afterEvaluate {
    publishing {
        publications {
            register<MavenPublication>("release") {
                from(components["release"])
                groupId = "com.github.Wuqiusen"
                artifactId = "KotlinNetWork"
                version = System.getenv("VERSION")?.takeIf { System.getenv("JITPACK") == "true" } ?: "1.0.0-SNAPSHOT"

                pom {
                    name.set("KotlinNetWork")
                    description.set("基于 OkHttp + Retrofit + 协程的 Android 网络框架")
                    url.set("https://github.com/Wuqiusen/KotlinNetWork")
                }
            }
        }
    }
}

dependencies {
    // 使用方要写 Retrofit 注解、OkHttp 拦截器、Gson 配置，所以这几个用 api 暴露
    api(libs.retrofit)
    api(libs.okhttp)
    api(libs.gson)
    api(libs.kotlinx.coroutines.core)
    implementation(libs.retrofit.converter.gson)
    implementation(libs.okhttp.logging)

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}
