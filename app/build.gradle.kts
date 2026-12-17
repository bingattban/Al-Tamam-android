
import java.util.Properties
import java.io.FileInputStream
import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

val keystorePropsFile = rootProject.file("release.properties")
val keystoreProps = Properties()

if (keystorePropsFile.exists()) {
    FileInputStream(keystorePropsFile).use { keystoreProps.load(it) }
}

// Official CI signing is explicitly opt-in. Never fall back to an unsigned
// release or to local properties if official credentials are incomplete.
val officialSigning = providers.environmentVariable("ALTAMAM_SIGNED_RELEASE").orNull == "true"
val signingNames = mapOf(
    "storeFile" to "KEYSTORE_FILE",
    "storePassword" to "KEYSTORE_PASSWORD",
    "keyAlias" to "KEY_ALIAS",
    "keyPassword" to "KEY_PASSWORD"
)
val signingValues = signingNames.mapValues { (key, envName) ->
    if (officialSigning) providers.environmentVariable(envName).orNull
    else keystoreProps.getProperty(key)
}
val hasValidSigningProps = signingValues.values.all { !it.isNullOrBlank() }
if (officialSigning) {
    require(!keystorePropsFile.exists()) { "Official signing cannot use local release.properties" }
    require(hasValidSigningProps) { "Official signing credentials are incomplete" }
    require(rootProject.file(signingValues.getValue("storeFile")!!).isFile) {
        "Official signing keystore is missing"
    }
}


val sqlcipherProbe = providers.gradleProperty("sqlcipherProbe").orNull == "true"
// Only opt-in acceptance builds use a different Android sandbox/UID.
val acceptanceSandbox = sqlcipherProbe || providers.gradleProperty("acceptanceSandbox").orNull == "true"
val cloudPilot = providers.gradleProperty("cloudPilot").orNull == "true"
// Only the isolated local acceptance APK may receive the CI preview number.
val fieldVersion = providers.gradleProperty("fieldPreviewVersion").orNull?.let { value ->
    require(acceptanceSandbox && !sqlcipherProbe && !cloudPilot && !officialSigning && !keystorePropsFile.exists()) {
        "Field preview version requires an isolated local acceptance workspace"
    }
    require(Regex("[1-9][0-9]{0,9}").matches(value)) { "Invalid field preview version" }
    val number = value.toLong()
    require(number in 2..2100000000L) { "Field preview version out of range" }
    number.toInt()
}
// Separate preview version for Cloud Pilot only. Never changes ordinary builds.
val pilotVersion = providers.gradleProperty("cloudPilotVersion").orNull?.let { value ->
    require(cloudPilot && acceptanceSandbox && !sqlcipherProbe && !officialSigning && !keystorePropsFile.exists()) {
        "Pilot preview version requires an isolated Cloud Pilot workspace"
    }
    require(Regex("[1-9][0-9]{0,9}").matches(value)) { "Invalid pilot preview version" }
    val number = value.toLong()
    require(number in 2..2100000000L) { "Pilot preview version out of range" }
    number.toInt()
}
if (cloudPilot) {
    require(acceptanceSandbox && !sqlcipherProbe && !officialSigning && !keystorePropsFile.exists()) {
        "Cloud pilot requires an isolated unsigned debug acceptance workspace"
    }
}

// Field signing is a separate opt-in local rehearsal, never an official Release.
val fieldSigningMode = providers.environmentVariable("ALTAMAM_FIELD_SIGNING").orNull
require(fieldSigningMode == null || fieldSigningMode == "true" || fieldSigningMode == "false") {
    "Invalid field signing mode"
}
val fieldSigning = fieldSigningMode == "true"
val fieldSigningNames = mapOf(
    "storeFile" to "ALTAMAM_FIELD_KEYSTORE_FILE",
    "storePassword" to "ALTAMAM_FIELD_STORE_PASSWORD",
    "keyAlias" to "ALTAMAM_FIELD_KEY_ALIAS",
    "keyPassword" to "ALTAMAM_FIELD_KEY_PASSWORD"
)
val fieldSigningValues = if (fieldSigning) fieldSigningNames.mapValues { (_, name) ->
    providers.environmentVariable(name).orNull
} else emptyMap()
// Only the dedicated, secret-free PR fixture may exercise signing inside CI.
val fieldFixtureMode = providers.environmentVariable("ALTAMAM_FIELD_FIXTURE").orNull
require(fieldFixtureMode == null || fieldFixtureMode == "true") { "Invalid field fixture mode" }
val fieldFixture = fieldFixtureMode == "true"
require(!fieldFixture || fieldSigning) { "Fixture must explicitly opt into field signing" }
if (fieldSigning) {
    if (fieldFixture) {
        val fixtureRef = providers.environmentVariable("GITHUB_REF").orNull.orEmpty()
        val fixtureRepo = providers.environmentVariable("GITHUB_REPOSITORY").orNull.orEmpty()
        require(providers.environmentVariable("CI").orNull == "true" &&
            providers.environmentVariable("GITHUB_ACTIONS").orNull == "true" &&
            providers.environmentVariable("GITHUB_EVENT_NAME").orNull == "pull_request" &&
            Regex("refs/pull/[1-9][0-9]*/merge").matches(fixtureRef) &&
            fixtureRepo == "bingattban/Al-Tamam-android" &&
            providers.environmentVariable("GITHUB_WORKFLOW_REF").orNull ==
                "$fixtureRepo/.github/workflows/field-signer-fixture.yml@$fixtureRef" &&
            providers.environmentVariable("KEYSTORE_BASE64").orNull.isNullOrBlank()) {
            "Field signing fixture requires the dedicated secret-free PR workflow"
        }
    } else {
        require(listOf("CI", "GITHUB_ACTIONS", "KEYSTORE_BASE64").none {
            !providers.environmentVariable(it).orNull.isNullOrBlank()
        }) { "Field signing is restricted to a local rehearsal without production secrets" }
    }
    require(fieldVersion != null && acceptanceSandbox && !sqlcipherProbe && !cloudPilot &&
        !officialSigning && !keystorePropsFile.exists() &&
        !rootProject.file("keystore.properties").exists()) {
        "Field signing requires an isolated versioned acceptance build"
    }
    require(signingNames.values.none { !providers.environmentVariable(it).orNull.isNullOrBlank() }) {
        "Field signing cannot consume production credentials"
    }
    require(fieldSigningValues.values.all { !it.isNullOrBlank() }) {
        "Field signing credentials are incomplete"
    }
    val fieldFile = File(fieldSigningValues.getValue("storeFile")!!)
    require(fieldFile.isAbsolute && fieldFile.isFile &&
        !fieldFile.canonicalFile.toPath().startsWith(rootProject.projectDir.canonicalFile.toPath())) {
        "Field keystore must be outside the source workspace"
    }
    if (fieldFixture) {
        val temp = providers.environmentVariable("RUNNER_TEMP").orNull.orEmpty()
        val fixtureDir = fieldFile.canonicalFile.parentFile
        require(temp.isNotBlank() && fixtureDir.parentFile == File(temp).canonicalFile &&
            Regex("altamam-field-fixture-[A-Za-z0-9_]+").matches(fixtureDir.name) &&
            fieldFile.name == "field-fixture.p12" &&
            fieldSigningValues.getValue("keyAlias") == "field-fixture") {
            "Only the disposable runner fixture key is allowed"
        }
    }
}

// Only the isolated pilot may consume build-time public connection settings.
// Reject partial configuration, other hosts and non-publishable credentials.
val pilotUrl = if (cloudPilot) providers.environmentVariable("ALTAMAM_PILOT_URL").orNull.orEmpty() else ""
val pilotKey = if (cloudPilot) providers.environmentVariable("ALTAMAM_PILOT_PUBLISHABLE_KEY").orNull.orEmpty() else ""
val pilotConfigured = pilotUrl.isNotEmpty() || pilotKey.isNotEmpty()
if (pilotConfigured) {
    require(pilotUrl == "https://mdsgceocupnlqawyfael.supabase.co" &&
        Regex("sb_publishable_[A-Za-z0-9_-]{16,256}").matches(pilotKey)) {
        "Invalid Cloud Pilot public configuration"
    }
}

android {
    if (cloudPilot) {
        sourceSets.getByName("debug").manifest.srcFile("src/cloudPilot/AndroidManifest.xml")
        sourceSets.getByName("debug").kotlin.directories += "src/cloudPilot/java"
    }
    if (sqlcipherProbe) {
        sourceSets.getByName("androidTest").kotlin.directories += "src/sqlcipherProbe/java"
    }
    namespace = "com.altamam.app"
    compileSdk = 36 
    
    // Release builds must not bypass fatal Lint findings.
    lint {
        checkReleaseBuilds = true
        abortOnError = true
    }
        
    signingConfigs {
        if (fieldSigning) {
            create("fieldPreview") {
                storeFile = File(fieldSigningValues.getValue("storeFile")!!)
                storePassword = fieldSigningValues.getValue("storePassword")!!
                keyAlias = fieldSigningValues.getValue("keyAlias")!!
                keyPassword = fieldSigningValues.getValue("keyPassword")!!
            }
        }
        if (hasValidSigningProps) {
            create("release") {
                storeFile = rootProject.file(signingValues.getValue("storeFile")!!)
                storePassword = signingValues.getValue("storePassword")!!
                keyAlias = signingValues.getValue("keyAlias")!!
                keyPassword = signingValues.getValue("keyPassword")!!
            }
        }
    }

    defaultConfig {
        applicationId = "com.altamam.app"
        testInstrumentationRunner = if (sqlcipherProbe) "com.altamam.app.SqlcipherProbeInstrumentation"
            else "com.altamam.app.FoundationInstrumentation"
        minSdk = 29 
        targetSdk = 36  
        versionCode = 1
        versionName = "1.0"
        
        vectorDrawables { 
            useSupportLibrary = true
        }
    }
    
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17 
        targetCompatibility = JavaVersion.VERSION_17 
    }

    buildTypes {
        debug {
            if (acceptanceSandbox) applicationIdSuffix = ".acceptance"
        }
        release {
            if (hasValidSigningProps) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    // Configure the optional signer separately from the protected application-ID block.
    if (fieldSigning) {
        buildTypes.getByName("debug").signingConfig = signingConfigs.getByName("fieldPreview")
    }

    // Separate the optional pilot resource from the application-ID isolation rule.
    if (cloudPilot) {
        buildTypes.getByName("debug").resValue("string", "pilot_embedded_publishable_key", if (pilotConfigured) pilotKey else "manual")
    }

    buildFeatures {
        if (cloudPilot) resValues = true
        viewBinding = true
        compose = true
        
    }
    packaging {
        jniLibs {
            // Code On The Go may ship an llvm-strip that cannot execute on the phone.
            // Keep this prebuilt Compose dependency intact, rather than attempting to strip it.
            keepDebugSymbols.add("**/libandroidx.graphics.path.so")
        }
        resources {
            resources.excludes.add("/META-INF/{AL2.0,LGPL2.1}")
            resources.excludes.add("META-INF/kotlinx_coroutines_core.version")

            // The part below is only needed for compose builds.
            // This packaging block is required to solve interdependency conflicts.
            // They arise only when using local maven repo, so I suppose online repos have some way of solving such issues.

            // Caused by: com.android.builder.merge.DuplicateRelativeFileException: 4 files found with path 'commonMain/default/linkdata/module' from inputs:
            // - AndroidIDE\libs_source\gradle\localMvnRepository\androidx\collection\collection\1.4.2\collection-1.4.2.jar
            // - AndroidIDE\libs_source\gradle\localMvnRepository\androidx\lifecycle\lifecycle-common\2.8.7\lifecycle-common-2.8.7.jar
            // - AndroidIDE\libs_source\gradle\localMvnRepository\androidx\annotation\annotation\1.8.1\annotation-1.8.1.jar
            // - AndroidIDE\libs_source\gradle\localMvnRepository\org\jetbrains\kotlinx\kotlinx-coroutines-core\1.7.3\kotlinx-coroutines-core-1.7.3.jar
            // And some others.
            resources.pickFirsts.add("nonJvmMain/default/linkdata/package_androidx/0_androidx.knm")
            resources.pickFirsts.add("nonJvmMain/default/linkdata/root_package/0_.knm")
            resources.pickFirsts.add("nonJvmMain/default/linkdata/module")

            resources.pickFirsts.add("nativeMain/default/linkdata/root_package/0_.knm")
            resources.pickFirsts.add("nativeMain/default/linkdata/module")

            resources.pickFirsts.add("commonMain/default/linkdata/root_package/0_.knm")
            resources.pickFirsts.add("commonMain/default/linkdata/module")
            resources.pickFirsts.add("commonMain/default/linkdata/package_androidx/0_androidx.knm")

            resources.pickFirsts.add("META-INF/kotlin-project-structure-metadata.json")

            resources.merges.add("commonMain/default/manifest")
            resources.merges.add("nonJvmMain/default/manifest")
            resources.merges.add("nativeMain/default/manifest")
        }
    }
    
    configurations.all {
        resolutionStrategy {
            // Keep the Kotlin runtime aligned with the compiler.
            force("org.jetbrains.kotlin:kotlin-stdlib:2.3.21")
            force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.3.21")
            force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.3.21")
    
        }
    }
}

// Leave normal, Release and probe version metadata unchanged.
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        if (fieldSigning) variant.enable = false
    }
    onVariants(selector().withBuildType("debug")) { variant ->
        // Cloud Pilot must coexist with the offline acceptance APK on a phone.
        // Keep its namespace and all ordinary/field/production identities unchanged.
        if (cloudPilot) variant.applicationId.set("com.altamam.app.cloudpilot")
        pilotVersion?.let { number ->
            variant.outputs.forEach { output ->
                output.versionCode.set(number)
                output.versionName.set("1.0-pilot.$number")
            }
        }
        fieldVersion?.let { number ->
            variant.outputs.forEach { output ->
                output.versionCode.set(number)
                output.versionName.set("1.0-field.$number")
            }
        }
    }
}

tasks.withType<JavaCompile> {
    options.compilerArgs.add("-Xlint:deprecation")
}


kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget("17"))
    }
}
 

dependencies {
    // Only the disposable instrumentation APK receives these dependencies.
    if (sqlcipherProbe) {
        androidTestImplementation("net.zetetic:sqlcipher-android:4.17.0@aar")
        androidTestImplementation("androidx.sqlite:sqlite:2.6.2")
    }


    implementation(libs.androidx.startup.runtime)
    implementation(libs.androidx.interpolator)
    implementation(libs.android.material)
    implementation(libs.androidx.appcompat)
    // The phone toolchain previously built with Core KTX 1.8.0.
    // Request it directly instead of relying on a missing transitive 1.2.0 artifact.
    // Normal conflict resolution can select a newer version if required by Compose.
    implementation("androidx.core:core-ktx:1.8.0")
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    implementation("androidx.compose.ui:ui:1.7.8")
    implementation("androidx.compose.foundation:foundation:1.7.8")
    implementation("androidx.compose.material3:material3:1.3.1")
}
