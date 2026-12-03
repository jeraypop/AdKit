import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.tasks.GenerateModuleMetadata

plugins {
    // AGP 9 已内置 Kotlin 支持，不再需要 org.jetbrains.kotlin.android 插件
    alias(libs.plugins.android.library)
    id("maven-publish")
}

// JitPack / mavenLocal 统一坐标：com.github.jeraypop:AdKit
group = "com.github.jeraypop"
version = "1.0.15"

android {
    namespace = "com.jeraypop.adkit"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }

    lint {
        abortOnError = false
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // 编译期只需要穿山甲 API；GDT 与 adapter 由 POM 在运行时带入
    compileOnly(files("libs/open_ad_sdk.aar"))
    compileOnly(libs.androidx.appcompat)
    compileOnly(libs.androidx.recyclerview)
    implementation(libs.androidx.annotation)
    // 系统启动页接管（setKeepOnScreenCondition），运行时必须存在
    implementation(libs.androidx.core.splashscreen)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            afterEvaluate {
                from(components["release"])
            }
            artifactId = "AdKit"
            pom {
                packaging = "aar"
                withXml {
                    val root = asNode()
                    val existing = root.get("dependencies") as groovy.util.NodeList
                    val dependencies = if (existing.isNotEmpty()) {
                        existing[0] as groovy.util.Node
                    } else {
                        root.appendNode("dependencies")
                    }

                    fun addDependency(groupId: String, artifactId: String, version: String, scope: String) {
                        val dependency = dependencies.appendNode("dependency")
                        dependency.appendNode("groupId", groupId)
                        dependency.appendNode("artifactId", artifactId)
                        dependency.appendNode("version", version)
                        dependency.appendNode("scope", scope)
                    }

                    // 同一 JitPack 构建里发布的三个广告 SDK artifact
                    addDependency("com.github.jeraypop", "open_ad_sdk", project.version.toString(), "runtime")
                    addDependency("com.github.jeraypop", "GDTSDK", project.version.toString(), "runtime")
                    addDependency("com.github.jeraypop", "mediation_gdt_adapter", project.version.toString(), "runtime")

                    // 广告 SDK 运行所需的 AndroidX 依赖（版本与 FunRotation 对齐）
                    addDependency("androidx.appcompat", "appcompat", libs.versions.appcompat.get(), "compile")
                    addDependency("androidx.recyclerview", "recyclerview", libs.versions.recyclerview.get(), "compile")
                    addDependency("androidx.core", "core-splashscreen", libs.versions.splashscreen.get(), "compile")
                }
            }
        }

        register<MavenPublication>("pangleSdk") {
            artifactId = "open_ad_sdk"
            artifact("libs/open_ad_sdk.aar") {
                extension = "aar"
            }
            pom {
                packaging = "aar"
            }
        }

        register<MavenPublication>("gdtSdk") {
            artifactId = "GDTSDK"
            artifact("libs/GDTSDK.unionNormal.4.701.1571.aar") {
                extension = "aar"
            }
            pom {
                packaging = "aar"
            }
        }

        register<MavenPublication>("gdtAdapter") {
            artifactId = "mediation_gdt_adapter"
            artifact("libs/mediation_gdt_adapter_4.701.1571.1.aar") {
                extension = "aar"
            }
            pom {
                packaging = "aar"
            }
        }
    }
}

// 让消费者统一走 POM，避免 Gradle Module Metadata 丢失三个广告 AAR 依赖
tasks.withType<GenerateModuleMetadata>().configureEach {
    enabled = false
}
