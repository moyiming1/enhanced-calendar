import java.time.Month
import com.android.build.api.instrumentation.AsmClassVisitorFactory
import com.android.build.api.instrumentation.ClassContext
import com.android.build.api.instrumentation.ClassData
import com.android.build.api.instrumentation.InstrumentationParameters
import com.android.build.api.instrumentation.InstrumentationScope
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jetbrains.kotlin.konan.properties.Properties
import java.io.FileInputStream

plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.ksp)
    alias(libs.plugins.detekt)
}

val keystorePropertiesFile: File = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

fun hasSigningVars(): Boolean {
    return providers.environmentVariable("SIGNING_KEY_ALIAS").orNull != null
            && providers.environmentVariable("SIGNING_KEY_PASSWORD").orNull != null
            && providers.environmentVariable("SIGNING_STORE_FILE").orNull != null
            && providers.environmentVariable("SIGNING_STORE_PASSWORD").orNull != null
}

base {
    val versionCode = project.property("VERSION_CODE").toString().toInt()
    archivesName = "calendar-$versionCode"
}

android {
    compileSdk = project.libs.versions.app.build.compileSDKVersion.get().toInt()

    defaultConfig {
        applicationId = "cn.mogroup.mocalendar"
        minSdk = project.libs.versions.app.build.minimumSDK.get().toInt()
        targetSdk = project.libs.versions.app.build.targetSDK.get().toInt()
        versionCode = project.property("VERSION_CODE").toString().toInt()
        versionName = project.property("VERSION_NAME").toString()
        vectorDrawables.useSupportLibrary = true
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ksp {
            arg("room.schemaLocation", "$projectDir/schemas")
        }
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            register("release") {
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
            }
        } else if (hasSigningVars()) {
            register("release") {
                keyAlias = providers.environmentVariable("SIGNING_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("SIGNING_KEY_PASSWORD").get()
                storeFile = file(providers.environmentVariable("SIGNING_STORE_FILE").get())
                storePassword = providers.environmentVariable("SIGNING_STORE_PASSWORD").get()
            }
        } else {
            logger.warn("Warning: No signing config found. Build will be unsigned.")
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystorePropertiesFile.exists() || hasSigningVars()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    flavorDimensions.add("variants")
    productFlavors {
        register("foss")
        register("gplay")
    }

    sourceSets {
        getByName("main").java.directories.add("src/main/kotlin")
    }

    compileOptions {
        val currentJavaVersionFromLibs = JavaVersion.valueOf(libs.versions.app.build.javaVersion.get().toString())
        sourceCompatibility = currentJavaVersionFromLibs
        targetCompatibility = currentJavaVersionFromLibs
    }

    dependenciesInfo {
        includeInApk = false
    }

    androidResources {
        @Suppress("UnstableApiUsage")
        generateLocaleConfig = true
    }

    tasks.withType<KotlinCompile> {
        compilerOptions.jvmTarget.set(
            JvmTarget.fromTarget(project.libs.versions.app.build.kotlinJVMTarget.get())
        )
    }

    namespace = project.property("APP_ID").toString()

    lint {
        checkReleaseBuilds = false
        abortOnError = true
        warningsAsErrors = false
        baseline = file("lint-baseline.xml")
        lintConfig = rootProject.file("lint.xml")
    }

    bundle {
        language {
            enableSplit = false
        }
    }
}

detekt {
    baseline = file("detekt-baseline.xml")
    config.setFrom("$rootDir/detekt.yml")
    buildUponDefaultConfig = true
    allRules = false
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(libs.fossify.commons)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.androidx.print)
    implementation(libs.bundles.room)
    implementation(libs.androidx.work.runtime.ktx)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.ext.truth)
    ksp(libs.androidx.room.compiler)
    detektPlugins(libs.compose.detekt)
}

// The shared UI library otherwise redirects a randomly selected startup to its own distribution.
abstract class MoCalendarStartup : AsmClassVisitorFactory<InstrumentationParameters.None> {
    override fun isInstrumentable(classData: ClassData) =
        classData.className == "org.fossify.commons.activities.BaseSimpleActivity" ||
            classData.className == "org.fossify.commons.compose.theme.AppThemeKt"

    override fun createClassVisitor(classContext: ClassContext, nextClassVisitor: ClassVisitor): ClassVisitor =
        object : ClassVisitor(Opcodes.ASM9, nextClassVisitor) {
            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?,
                                     exceptions: Array<out String>?): MethodVisitor {
                val next = super.visitMethod(access, name, descriptor, signature, exceptions)
                return object : MethodVisitor(Opcodes.ASM9, next) {
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                        if (opcode == Opcodes.INVOKESTATIC && owner == "org/fossify/commons/extensions/ActivityKt" &&
                            name == "showModdedAppWarning" && descriptor == "(Lorg/fossify/commons/activities/BaseSimpleActivity;)V") {
                            super.visitInsn(Opcodes.POP)
                        } else if (opcode == Opcodes.INVOKESTATIC &&
                            owner == "org/fossify/commons/compose/extensions/ComposeActivityExtensionsKt" &&
                            name == "FakeVersionCheck" && descriptor == "(Landroidx/compose/runtime/Composer;I)V") {
                            super.visitInsn(Opcodes.POP2)
                        } else super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
                    }
                }
            }
        }
}

androidComponents.onVariants { variant ->
    variant.instrumentation.transformClassesWith(MoCalendarStartup::class.java, InstrumentationScope.ALL) {}
}

// Activity aliases have to be declared at build time. Share the 12 month
// and 31 day vectors between all valid dates, including Feb 29.
abstract class CalendarIcons : DefaultTask() {
    @get:OutputDirectory abstract val icons: DirectoryProperty
    @get:OutputFile abstract val aliases: RegularFileProperty

    @TaskAction fun generate() {
        val ns = "http://schemas.android.com/apk/res/android"
        val root = icons.get().asFile
        val layers = root.resolve("drawable").apply { mkdirs() }
        // Incremental builds may still contain the date masks generated before v24.
        layers.listFiles()?.filter { it.name.startsWith("mo_status_") && it.extension == "xml" }?.forEach { it.delete() }
        root.resolve("values/mo_status_dates.xml").delete()
        val launchers = root.resolve("mipmap-anydpi-v26").apply { mkdirs() }
        // Original single-stroke numerals on a 16 x 26 grid.
        val paths = listOf(
            "M8 0 C2 0 0 5 0 13 S2 26 8 26 S16 21 16 13 S14 0 8 0Z",
            "M2 5 L9 0 V26",
            "M0 7 C1 -3 16 -2 16 7 C16 12 11 16 0 26 H16",
            "M0.5 6 C1 -2 15 -2 15 6 C15 10 12 12.5 7 12.5 C13 12.5 16 15 16 19 C16 28 1 28 0 20",
            "M13 26 V0 H11.8 L-0.4 17 V18 H17",
            "M15 0 H2 L1 12 C7 6 16 10 16 17.5 C16 28 2 29 0 20",
            "M15 4 C12 -2 0 -4 0 14 C0 30 16 29 16 17.8 C16 8 2 7 0.3 17",
            "M0 0 H16 V1 L5 26",
            "M8 12 C-1 12 -1 -0.2 8 -0.2 C17 -0.2 17 12 8 12 C-3 12 -3 26 8 26 C19 26 19 12 8 12Z",
            "M1 22 C4 28 16 30 16 12 C16 -4 0 -3 0 8.2 C0 18 14 19 15.7 9",
            "M-3 26 Q1 21 1 14 V0 H20 V24 Q20 26 15 25.5 M1 8 H20 M1 16 H20"
        )
        fun layer(value: Int, month: Boolean) {
            val parts = value.toString().map { it.digitToInt() } + if (month) listOf(10) else emptyList()
            val scale = if (month) 0.46 else 0.87
            val width = if (month) 3.8 else 3.0
            val top = if (month) 31.5 else 52.5
            // Fit each line to its visible strokes. The 1 is narrower than the
            // other digits, and the left foot of 月 extends three units back.
            val origins = mutableListOf<Double>()
            var end = 0.0
            for (glyph in parts) {
                val gap = when {
                    origins.isEmpty() -> 0.0
                    glyph == 10 -> 7.5
                    else -> 6.6
                }
                val start = end + gap
                val origin = when (glyph) {
                    1 -> start - 2.0
                    10 -> start + 3.0
                    else -> start
                }
                origins.add(origin)
                end = origin + when (glyph) {
                    1 -> 9.0
                    10 -> 20.0
                    else -> 16.0
                }
            }
            // Centre the stem of a standalone 1 rather than its short flag.
            val center = if (!month && value == 1) 6.0 else end / 2
            val color = if (month) "@color/mo_paper_red" else "@color/mo_main"
            val kind = if (month) "month" else "day"
            layers.resolve("mo_${kind}_$value.xml").writeText(buildString {
                appendLine("""<vector xmlns:android="$ns" android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">""")
                parts.forEachIndexed { i, digit ->
                    val x = 54.0 + (origins[i] - center) * scale
                    appendLine("""<group android:translateX="$x" android:translateY="$top" android:scaleX="$scale" android:scaleY="$scale">""")
                    appendLine("""<path android:strokeColor="$color" android:strokeWidth="$width" android:strokeLineCap="round" android:strokeLineJoin="round" android:pathData="${paths[digit]}"/></group>""")
                }
                appendLine("</vector>")
            })
        }
        (1..12).forEach { layer(it, true) }
        (1..31).forEach { layer(it, false) }
        val target = "org.fossify.calendar.activities.SplashActivity"
        aliases.get().asFile.apply {
            parentFile.mkdirs()
            writeText(buildString {
                appendLine("""<manifest xmlns:android="$ns"><application><activity android:name="$target"/>""")
                for (month in Month.values()) for (day in 1..month.maxLength()) {
                    val code = month.value * 100 + day
                    val name = "mo_date_$code"
                    val face = """<layer-list><item android:drawable="@drawable/mo_month_${month.value}"/><item android:drawable="@drawable/mo_day_$day"/></layer-list>"""
                    launchers.resolve("$name.xml").writeText("""
                        <adaptive-icon xmlns:android="$ns">
                            <background android:drawable="@color/mo_paper_top" />
                            <foreground>$face</foreground>
                            <monochrome>$face</monochrome>
                        </adaptive-icon>
                    """.trimIndent())
                    appendLine("""
                        <activity-alias android:name="$target.Date$code" android:enabled="false" android:exported="true"
                            android:targetActivity="$target" android:icon="@mipmap/$name" android:roundIcon="@mipmap/$name">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN"/>
                                <category android:name="android.intent.category.LAUNCHER"/>
                                <category android:name="android.intent.category.APP_CALENDAR"/>
                            </intent-filter>
                        </activity-alias>
                    """.trimIndent())
                }
                appendLine("</application></manifest>")
            })
        }
    }
}

val dateIcons = tasks.register<CalendarIcons>("generateCalendarIcons") {
    icons.set(layout.buildDirectory.dir("generated/calendarIcons/res"))
    aliases.set(layout.buildDirectory.file("generated/calendarIcons/AndroidManifest.xml"))
}
androidComponents.onVariants { variant ->
    variant.sources.res?.addGeneratedSourceDirectory(dateIcons, CalendarIcons::icons)
    variant.sources.manifests.addGeneratedManifestFile(dateIcons, CalendarIcons::aliases)
}
