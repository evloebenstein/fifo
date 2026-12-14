import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Aplicar Google Services solo si google-services.json está presente localmente
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

// Cargar API keys desde local.properties o variables de entorno
val localProps = Properties().apply {
    val propFile = rootProject.file("local.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}

val openAiKey: String = localProps.getProperty("OPENAI_API_KEY")
    ?: (project.findProperty("OPENAI_API_KEY") as? String)
    ?: System.getenv("OPENAI_API_KEY") ?: ""

val groqKey: String = localProps.getProperty("GROQ_API_KEY")
    ?: (project.findProperty("GROQ_API_KEY") as? String)
    ?: System.getenv("GROQ_API_KEY") ?: ""

// Escapa un valor para incrustarlo como literal String en BuildConfig.
fun quotedForBuildConfig(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
        .replace("\n", "\\n").replace("\r", "\\r") + "\""

// Google OAuth WEB client id (client_type 3) para pedir ID tokens verificables.
// Se lee de google-services.json si está presente; NUNCA depende de recursos
// generados por Firebase (R.string.default_web_client_id), para compilar en CI
// aunque ese archivo no exista. Cadena de respaldo igual que las API keys.
val googleWebClientId: String = run {
    val gsFile = file("google-services.json")
    var fromGoogleServices = ""
    if (gsFile.exists()) {
        try {
            val root = groovy.json.JsonSlurper().parseText(gsFile.readText()) as? Map<*, *>
            val clients = root?.get("client") as? List<*>
            val firstClient = clients?.firstOrNull() as? Map<*, *>
            val oauthClients = firstClient?.get("oauth_client") as? List<*>
            val webClient = oauthClients?.firstOrNull { entry ->
                (entry as? Map<*, *>)?.get("client_type")?.toString() == "3"
            } as? Map<*, *>
            fromGoogleServices = webClient?.get("client_id") as? String ?: ""
        } catch (e: Exception) {
            fromGoogleServices = ""
        }
    }
    fromGoogleServices.ifBlank {
        localProps.getProperty("GOOGLE_WEB_CLIENT_ID")
            ?: (project.findProperty("GOOGLE_WEB_CLIENT_ID") as? String)
            ?: System.getenv("GOOGLE_WEB_CLIENT_ID") ?: ""
    }
}

// Token de dispositivo compartido para los endpoints del backend que exigen
// la cabecera X-Fifo-Device-Token (GET /users, POST /auth/login).
val fifoDeviceToken: String = localProps.getProperty("FIFO_DEVICE_TOKEN")
    ?: (project.findProperty("FIFO_DEVICE_TOKEN") as? String)
    ?: System.getenv("FIFO_DEVICE_TOKEN") ?: ""

// URL del backend propio para hosts remotos/túnel (issue #16). Vacío = defecto
// localhost con conmutación USB/emulador; con valor se usa tal cual (https
// incluido) y no hay fallback. No debe incrustar credenciales.
// Precedencia: local.properties > -PbackendUrl (alias -PBACKEND_URL) > env > "".
val backendUrl: String = localProps.getProperty("BACKEND_URL")
    ?: (project.findProperty("backendUrl") as? String)
    ?: (project.findProperty("BACKEND_URL") as? String)
    ?: System.getenv("BACKEND_URL") ?: ""

android {
    namespace = "com.fifo.voicepipeline"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.fifo.voicepipeline"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        buildConfigField("String", "OPENAI_API_KEY", "\"$openAiKey\"")
        buildConfigField("String", "GROQ_API_KEY", "\"$groqKey\"")
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", quotedForBuildConfig(googleWebClientId))
        buildConfigField("String", "FIFO_DEVICE_TOKEN", quotedForBuildConfig(fifoDeviceToken))
        buildConfigField("String", "BACKEND_URL", quotedForBuildConfig(backendUrl))
        // Flag de una release: apagado en debug, encendido en release (ver buildTypes).
        buildConfigField("boolean", "VOICE_SESSION_ENABLED", "false")
    }

    buildTypes {
        debug {
            buildConfigField("boolean", "VOICE_SESSION_ENABLED", "false")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            buildConfigField("boolean", "VOICE_SESSION_ENABLED", "true")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.8"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // ── Compose ─────────────────────────────────────
    val composeBom = platform("androidx.compose:compose-bom:2024.02.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // ── Core ────────────────────────────────────────
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")

    // ── Trabajo en segundo plano (ideación proactive, issue #23) ──
    // 2.9.1: última serie compilada antes de Kotlin 2.0; 2.10+ exige metadatos
    // de Kotlin 2.0 y el proyecto fija Kotlin 1.9.22.
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // ── WebSocket Server ────────────────────────────
    implementation("org.java-websocket:Java-WebSocket:1.5.6")

    // ── HTTP Client (para APIs de nube) ─────────────
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")

    // ── JSON ────────────────────────────────────────
    implementation("com.google.code.gson:gson:2.10.1")

    // ── Coroutines ──────────────────────────────────
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // ── Google Play Services Auth ───────────────────
    implementation("com.google.android.gms:play-services-auth:21.0.0")

    // ── Testing ─────────────────────────────────────
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")
    // org.json real para tests JVM: los adaptadores usan org.json, cuyo stub de
    // android.jar devuelve valores por defecto y no permite afirmar payloads.
    testImplementation("org.json:json:20231013")
    // Servidor HTTP local para probar la frontera de red (cabeceras y payloads).
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
