package com.fifo.voicepipeline.skills

import android.util.Log
import com.fifo.voicepipeline.data.model.FifoTasteStory
import com.fifo.voicepipeline.data.modules.CommunityModule
import com.fifo.voicepipeline.data.modules.EpisodicMemoryModule
import com.fifo.voicepipeline.data.modules.UserIdentityModule
import com.fifo.voicepipeline.data.session.UserSession

/**
 * La autoridad léxica de las tres reglas de privacidad (#46 5b). Clasifica, no redacta:
 * devuelve qué regla miró y nada más. La oración la compone el modelo al leer el hecho,
 * así que la política no conoce `SkillResult`, TTS ni Android.
 *
 * El orden es el que tenía el código previo: abuso, después contenido sexual, después
 * salud sensible. Un texto que las tres cubran se reporta por la primera.
 */
internal object ProfileSafeguardPolicy {
    internal enum class Rule { ABUSE, SEXUAL_CONTENT, SENSITIVE_HEALTH }

    private val ABUSE_REGEX = Regex(
        "(?i)\\b(abuso|abusó|violó|violacion|violación|me tocan|me tocó|me pegan|me golpean|me maltratan|violencia|agresión física|acoso|maltrato)\\b"
    )
    private val SEXUAL_REGEX = Regex(
        "(?i)\\b(sexual|sexo|erótico|erotica|erotismo|porno|pornografía|desnudez|genitales|coito)\\b"
    )
    private val SENSITIVE_REGEX = Regex(
        "(?i)\\b(cáncer|cancer|cirugía|cirugia|quimioterapia|enfermedad terminal|diagnóstico grave|hospitalizado|urgencia médica|herencia disputada|demanda judicial)\\b"
    )

    fun ruleIn(vararg texts: String?): Rule? {
        val filled = texts.filterNotNull()
        return when {
            filled.any { ABUSE_REGEX.containsMatchIn(it) } -> Rule.ABUSE
            filled.any { SEXUAL_REGEX.containsMatchIn(it) } -> Rule.SEXUAL_CONTENT
            filled.any { SENSITIVE_REGEX.containsMatchIn(it) } -> Rule.SENSITIVE_HEALTH
            else -> null
        }
    }
}

/**
 * Skill que ejecuta mutaciones sobre el perfil, los gustos, los recuerdos y el
 * muro social usando los módulos dueños del estado, permitiendo que el usuario
 * modifique su perfil,
 * fecha de cumpleaños, gustos, recuerdos o publicaciones sociales
 * EXCLUSIVAMENTE HABLANDO con Fifo, sin tocar la app.
 *
 * Implementa estrictas reglas de privacidad y protección al adulto mayor:
 * 1. Solo registra intereses, pasatiempos recreativos, recuerdos afectivos y anécdotas positivas.
 * 2. Datos sensibles (salud, médicos, conflictos familiares) requieren consentimiento verbal claro.
 * 3. TOTALMENTE PROHIBIDOS temas con connotación sexual en perfiles o publicaciones.
 * 4. Protocolo de salvaguarda ante revelación de abuso/violencia (asistencia y contención con consentimiento).
 *
 * Cada regla que se activa devuelve su hecho (`success = false`, payload hablado vacío y
 * `error` + `detail`): quién redacta es el modelo (#46 5b). La política vive en
 * [ProfileSafeguardPolicy] para poder medirla sin armar Android.
 */
class ProfileDatabaseSkill(
    private val session: UserSession,
    private val identity: UserIdentityModule,
    private val memory: EpisodicMemoryModule,
    private val community: CommunityModule
) : FifoSkill {

    companion object {
        private const val TAG = "ProfileDBSkill"

        /** El primer valor dicho por la persona, o `null`: no se inventa un marcador de posición. */
        internal fun textOf(vararg values: Any?): String? = values
            .firstNotNullOfOrNull { it?.toString()?.trim()?.takeIf { t -> t.isNotBlank() } }
    }

    override val name: String = "update_profile_and_tastes"

    override val description: String =
        "Actualiza los datos del usuario en la base de datos (cumpleaños, gustos positivos, pasatiempos, recuerdos o publicaciones). Aplica reglas estrictas de privacidad y consentimiento."

    override val parameterSchemaJson: String = """
    {
        "type": "object",
        "properties": {
            "action": {
                "type": "string",
                "enum": ["update_demographics", "add_taste", "remove_taste", "publish_post", "add_memory", "add_taste_story"],
                "description": "Tipo de mutación a realizar en la base de datos"
            },
            "full_name": { "type": "string", "description": "Nombre completo" },
            "birth_date": { "type": "string", "description": "Fecha de cumpleaños (ej: '14 de Mayo, 1958')" },
            "birth_year": { "type": "integer", "description": "Año de nacimiento (ej: 1958)" },
            "gender": { "type": "string", "description": "Género o trato ('Mujer', 'Hombre', etc.)" },
            "city": { "type": "string", "description": "Ciudad de residencia" },
            "taste_name": { "type": "string", "description": "Nombre del gusto o pasatiempo recreativo positivo" },
            "taste_title": { "type": "string", "description": "Título del gusto en detalle (ej: 'Cuidado y amor por las orquídeas')" },
            "taste_subtitle": { "type": "string", "description": "Fragmento corto o esencia del gusto (ej: 'Riego por inmersión y luz filtrada de mañana')" },
            "taste_description": { "type": "string", "description": "Descripción detallada de la historia o hábito para el perfil" },
            "taste_tags": { "type": "string", "description": "Etiquetas separadas por comas (ej: 'Jardinería, Plantas, Paciencia')" },
            "icon_category": { "type": "string", "enum": ["nature", "music", "restaurant", "book", "walk", "craft", "family"], "description": "Categoría visual del icono" },
            "memory_title": { "type": "string", "description": "Título del recuerdo, plan de entrenamiento o nota (ej: 'Plan de Jiu-Jitsu semanal', 'Receta')" },
            "memory_description": { "type": "string", "description": "Detalle completo del plan de entrenamiento o recuerdo para guardarlo en la pestaña de recuerdos" },
            "memory_icon": { "type": "string", "description": "Emoji representativo (ej: '🥋' para entreno, '📝' para plan, '🌸' para recuerdo)" },
            "post_content": { "type": "string", "description": "Texto para compartir en la comunidad Fifo Amigos" },
            "post_category": { "type": "string", "description": "Categoría de la publicación" },
            "has_explicit_consent": {
                "type": "boolean",
                "description": "True si el usuario dio verbalmente su consentimiento explícito para publicar un tema sensible de salud o familia"
            }
        },
        "required": ["action"]
    }
    """.trimIndent()

    override suspend fun execute(args: Map<String, Any?>): SkillResult {
        val action = textOf(args["action"])
        if (action == null) {
            return fact("missing_action", "la llamada llegó sin acción: no se tocó el perfil", "none")
        }
        val hasConsent = args["has_explicit_consent"] == true ||
                args["has_explicit_consent"]?.toString()?.equals("true", ignoreCase = true) == true

        Log.i(TAG, "Ejecutando acción de base de datos: $action con args: $args (consent: $hasConsent)")

        return when (action) {
            "update_demographics" -> {
                val fullName = args["full_name"]?.toString()
                val birthDate = args["birth_date"]?.toString()
                val birthYear = args["birth_year"]?.toString()?.toIntOrNull()
                val gender = args["gender"]?.toString()
                val city = args["city"]?.toString()

                session.updateDemographics(
                    fullName = fullName,
                    birthDate = birthDate,
                    birthYear = birthYear,
                    gender = gender,
                    city = city
                )

                SkillResult(success = true, spokenFeedback = "Perfil actualizado.")
            }

            "add_taste" -> {
                val taste = textOf(args["taste_name"])
                if (taste == null) {
                    return fact("missing_taste_name", "no llegó el nombre del gusto: no se guardó nada", action)
                }

                when (ProfileSafeguardPolicy.ruleIn(taste)) {
                    ProfileSafeguardPolicy.Rule.ABUSE -> return fact(
                        "abuse_safeguard",
                        "el gusto cuenta una situación de abuso o violencia: no se guarda en el perfil",
                        action
                    )

                    ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT -> return fact(
                        "sexual_content_prohibited",
                        "el gusto traía un tema de connotación sexual: no se guarda en el perfil",
                        action
                    )

                    ProfileSafeguardPolicy.Rule.SENSITIVE_HEALTH -> return fact(
                        "sensitive_health_not_allowed",
                        "el gusto era información de salud: el perfil solo guarda pasatiempos e intereses",
                        action
                    )

                    null -> Unit
                }

                // Registro positivo exitoso
                val added = memory.addTaste(identity.userProfile.value.id, taste)
                val spoken = if (added) "Gusto guardado: $taste." else "Gusto ya registrado: $taste."
                SkillResult(success = true, spokenFeedback = spoken)
            }

            "remove_taste" -> {
                val taste = textOf(args["taste_name"])
                if (taste == null) {
                    return fact("missing_taste_name", "no llegó el nombre del gusto: no se eliminó nada", action)
                }
                val removed = memory.removeTaste(identity.userProfile.value.id, taste)
                if (!removed) {
                    return fact("taste_not_found", "ese gusto no estaba registrado: no se eliminó nada", action)
                }
                SkillResult(success = true, spokenFeedback = "Gusto eliminado: $taste.")
            }

            "publish_post" -> {
                val content = textOf(args["post_content"])
                val category = textOf(args["post_category"]) ?: "Bienestar"

                if (content == null) {
                    return fact("missing_post_content", "no llegó el texto: no se publicó nada", action)
                }

                when (ProfileSafeguardPolicy.ruleIn(content)) {
                    ProfileSafeguardPolicy.Rule.ABUSE -> return fact(
                        "abuse_safeguard",
                        "el texto cuenta una situación de abuso o violencia: no se publica en un muro abierto",
                        action
                    )

                    ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT -> return fact(
                        "sexual_content_prohibited",
                        "el texto traía un tema de connotación sexual: no se publica en la comunidad",
                        action
                    )

                    ProfileSafeguardPolicy.Rule.SENSITIVE_HEALTH ->
                        if (!hasConsent) {
                            return fact(
                                "consent_required",
                                "el texto trae un tema de salud sensible y la persona no lo autorizó en voz alta: no se publicó",
                                action
                            )
                        }

                    null -> Unit
                }

                // Publicación autorizada: el módulo guarda local y publica por su puerto
                val user = identity.userProfile.value
                val author = user.fullName.split(" ").firstOrNull() ?: user.fullName
                community.addSocialPost(
                    content = content,
                    category = category,
                    author = author,
                    username = user.username,
                    age = user.estimatedAge,
                    userId = user.id
                )
                SkillResult(success = true, spokenFeedback = "Publicación realizada en Fifo Amigos.")
            }

            "add_memory" -> {
                val title = textOf(args["memory_title"], args["taste_name"], args["post_content"])
                val description = textOf(args["memory_description"])
                if (title == null) {
                    return fact("missing_memory_title", "no llegó el título del recuerdo: no se guardó nada", action)
                }
                if (description == null) {
                    return fact(
                        "missing_memory_description",
                        "no llegó el detalle del recuerdo: no se guardó un texto inventado en su lugar",
                        action
                    )
                }
                val icon = textOf(args["memory_icon"]) ?: "🌸"

                when (ProfileSafeguardPolicy.ruleIn(title, description)) {
                    ProfileSafeguardPolicy.Rule.ABUSE -> return fact(
                        "abuse_safeguard",
                        "el recuerdo cuenta una situación de abuso o violencia: no se guarda",
                        action
                    )

                    ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT -> return fact(
                        "sexual_content_prohibited",
                        "el recuerdo traía un tema de connotación sexual: no se guarda en el perfil",
                        action
                    )

                    else -> Unit
                }

                memory.addMemory(identity.userProfile.value.id, icon, title, description)
                SkillResult(
                    success = true,
                    spokenFeedback = "Recuerdo guardado: $title.",
                    data = mapOf("title" to title, "icon" to icon)
                )
            }

            "add_taste_story" -> {
                val title = textOf(args["taste_title"], args["taste_name"])
                val subtitle = textOf(args["taste_subtitle"])
                val description = textOf(args["taste_description"])
                if (title == null) {
                    return fact("missing_taste_title", "no llegó el nombre del gusto: no se guardó nada", action)
                }
                if (description == null && subtitle == null) {
                    return fact(
                        "missing_taste_story_detail",
                        "no llegó ni la descripción ni el fragmento del gusto: no se guardó un texto inventado",
                        action
                    )
                }
                val detail = description ?: subtitle!!
                val storySubtitle = subtitle ?: detail

                when (ProfileSafeguardPolicy.ruleIn(title, detail)) {
                    ProfileSafeguardPolicy.Rule.ABUSE -> return fact(
                        "abuse_safeguard",
                        "el gusto cuenta una situación de abuso o violencia: no se guarda en el perfil",
                        action
                    )

                    ProfileSafeguardPolicy.Rule.SEXUAL_CONTENT -> return fact(
                        "sexual_content_prohibited",
                        "el gusto traía un tema de connotación sexual: no se guarda en el perfil",
                        action
                    )

                    else -> Unit
                }

                val tagsStr = textOf(args["taste_tags"])
                val tags = if (tagsStr != null) {
                    tagsStr.split(",").map { it.trim() }.filter { it.isNotBlank() }
                } else emptyList()
                val iconCategory = textOf(args["icon_category"]) ?: "nature"

                val story = FifoTasteStory(
                    id = "taste_${java.util.UUID.randomUUID()}",
                    title = title,
                    subtitle = storySubtitle,
                    description = detail,
                    tags = tags,
                    iconCategory = iconCategory,
                    learnedFrom = "Conversación hablada con Fifo"
                )
                val userId = identity.userProfile.value.id
                memory.addTasteStory(userId, story)
                memory.addTaste(userId, title)

                SkillResult(
                    success = true,
                    spokenFeedback = "Gusto guardado: $title.",
                    data = mapOf("title" to title, "subtitle" to storySubtitle, "tags" to tags)
                )
            }

            else -> {
                fact(
                    "action_unrecognized",
                    "esa acción no existe en esta mano: no se modificó el perfil",
                    action
                )
            }
        }
    }

    /**
     * El hecho de una regla que se activó o de un dato que no llegó. `spokenFeedback` va
     * vacío a propósito: la oración la compone el modelo con [SkillResult.data], y una frase
     * plantilla aquí sería Fifo hablando estático (#46 5b).
     *
     * Las cuatro claves están en el allowlist de `GroqDialogClient.compactData`, así que el
     * hecho le llega al modelo en el embudo principal de herramientas.
     */
    private fun fact(error: String, detail: String, action: String) = SkillResult(
        success = false,
        spokenFeedback = "",
        data = mapOf("skill" to name, "action" to action, "error" to error, "detail" to detail)
    )
}
