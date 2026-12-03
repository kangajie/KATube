import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.InstrumentationScope
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.ksp)
    alias(libs.plugins.hilt.android)
}

android {
    namespace = "id.katube"
    compileSdk = 34

    defaultConfig {
        applicationId = "id.katube"
        minSdk = 26
        targetSdk = 34
        versionCode = 5
        versionName = "1.0.4"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Wajib untuk NewPipeExtractor (menggunakan API Java 8+ yang di-desugar)
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Di Kotlin 1.9.x, compose compiler versi dikontrol di sini
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.15"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/*.version"
            excludes += "DebugProbesKt.bin"
            excludes += "kotlin-tooling-metadata.json"
            excludes += "**/*.proto"
            excludes += "core/*.proto.bin"
            excludes += "**/*.kotlin_builtins"
            excludes += "org/mozilla/javascript/resources/Messages_zh_CN.properties"
            excludes += "org/mozilla/javascript/resources/Messages_fr.properties"
        }
    }
}

abstract class JdkApi26CompatVisitorFactory :
    AsmClassVisitorFactory<InstrumentationParameters.None> {

    override fun createClassVisitor(
        classContext: ClassContext,
        nextClassVisitor: ClassVisitor,
    ): ClassVisitor {
        val api = instrumentationContext.apiVersion.get()
        return object : ClassVisitor(api, nextClassVisitor) {
            override fun visitMethod(
                access: Int,
                name: String?,
                descriptor: String?,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor? {
                val mv = super.visitMethod(access, name, descriptor, signature, exceptions) ?: return null
                return object : MethodVisitor(api, mv) {
                    override fun visitMethodInsn(
                        opcode: Int,
                        owner: String?,
                        methodName: String?,
                        methodDesc: String?,
                        isInterface: Boolean,
                    ) {
                        if (opcode == Opcodes.INVOKESTATIC &&
                            owner == "java/net/URLEncoder" &&
                            methodName == "encode" &&
                            methodDesc == "(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;"
                        ) {
                            super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "id/katube/core/util/JdkBackportCompat",
                                "urlEncode",
                                methodDesc,
                                false,
                            )
                            return
                        }
                        if (opcode == Opcodes.INVOKESTATIC &&
                            owner == "java/net/URLDecoder" &&
                            methodName == "decode" &&
                            methodDesc == "(Ljava/lang/String;Ljava/nio/charset/Charset;)Ljava/lang/String;"
                        ) {
                            super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "id/katube/core/util/JdkBackportCompat",
                                "urlDecode",
                                methodDesc,
                                false,
                            )
                            return
                        }
                        if (opcode == Opcodes.INVOKEVIRTUAL &&
                            owner == "java/math/BigInteger" &&
                            methodName == "intValueExact" &&
                            methodDesc == "()I"
                        ) {
                            super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "id/katube/core/util/JdkBackportCompat",
                                "bigIntegerIntValueExact",
                                "(Ljava/math/BigInteger;)I",
                                false,
                            )
                            return
                        }
                        super.visitMethodInsn(opcode, owner, methodName, methodDesc, isInterface)
                    }
                }
            }
        }
    }

    override fun isInstrumentable(classData: ClassData): Boolean =
        classData.className != "id.katube.core.util.JdkBackportCompat"
}

androidComponents {
    onVariants { variant ->
        variant.instrumentation.transformClassesWith(
            JdkApi26CompatVisitorFactory::class.java,
            InstrumentationScope.ALL,
        ) {}
    }
}

dependencies {
    // Core library desugaring (wajib untuk NewPipeExtractor)
    coreLibraryDesugaring(libs.android.desugar.jdk)

    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    // Jetpack Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // Hilt (Dependency Injection)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // Media3 (ExoPlayer + background play)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.session)
    implementation(libs.media3.ui)

    // Room (database lokal)
    implementation(libs.androidx.room.runtime)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.room.ktx)

    // DataStore (preferensi)
    implementation(libs.androidx.datastore.preferences)

    // OkHttp (jaringan)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)

    // Coil (loading gambar) — Coil 2.x
    implementation(libs.coil.compose)

    // NewPipeExtractor (via JitPack)
    implementation(libs.newpipe.extractor)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Testing
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
