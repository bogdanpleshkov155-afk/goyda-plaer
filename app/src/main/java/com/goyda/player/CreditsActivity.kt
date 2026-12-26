package com.goyda.player

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Public list is read-only. Author editing is enabled only after GitHub confirms push permission. */
class CreditsActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var root: LinearLayout
    private lateinit var content: LinearLayout
    private lateinit var note: TextView
    private lateinit var copyDiagnosticButton: Button
    private var currentDiagnostic: String? = null
    private var document = JSONObject()
    @Volatile private var publicDocument: JSONObject? = null
    private var authorToken: String? = null
    private var remoteSha: String? = null
    private var isAuthor = false
    private var isPublishing = false
    private val draftPrefs by lazy { getSharedPreferences("credits_author_draft", MODE_PRIVATE) }
    private var hasRestoredDraft = false

    private val appearance by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    private val darkMode: Boolean get() = when (appearance.getString("theme_mode", "system")) {
        "dark" -> true
        "light" -> false
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }
    private val paletteAccent: Int get() {
        val raw = appearance.getString("custom_accent_hex", null)
        val custom = try { raw?.let { Color.parseColor(it) } } catch (_: Exception) { null }
        val palette = when (appearance.getString("palette", "Лавандовая")) {
            "Синяя" -> 0xFF315DA8.toInt()
            "Бирюзовая" -> 0xFF006A68.toInt()
            "Зелёная" -> 0xFF386A20.toInt()
            "Изумрудная" -> 0xFF006C4C.toInt()
            "Красная" -> 0xFFB3261E.toInt()
            "Розовая" -> 0xFF9A4078.toInt()
            "Монохромная" -> 0xFF555555.toInt()
            "Оранжевая" -> 0xFF9A4600.toInt()
            else -> 0xFF6750A4.toInt()
        }
        val base = custom ?: palette
        return if (!darkMode) base else blend(base, Color.WHITE, .28f)
    }
    private val accentContainer: Int get() = if (darkMode) blend(paletteAccent, Color.BLACK, .48f) else blend(paletteAccent, Color.WHITE, .78f)
    private val pageSurface: Int get() = if (darkMode) 0xFF141218.toInt() else 0xFFFFFBFE.toInt()
    private val cardSurface: Int get() = if (darkMode) 0xFF211F26.toInt() else 0xFFF3EDF7.toInt()
    private val primaryText: Int get() = if (darkMode) 0xFFE6E1E5.toInt() else 0xFF1D1B20.toInt()
    private val secondaryText: Int get() = if (darkMode) 0xFFCAC4D0.toInt() else 0xFF49454F.toInt()

    // Localize only the credits screen controls and explanatory UI.
    // The actual contributor names, roles and thank-you text remain untouched.
    private fun localized(value: String): String {
        val language = appearance.getString("app_language", "ru") ?: "ru"
        if (language == "ru") return value
        val maps = mapOf(
            "en" to mapOf("Благодарности" to "Credits", "Копировать ошибку загрузки" to "Copy loading error", "Ошибка загрузки благодарностей" to "Credits loading error", "Диагностика скопирована" to "Diagnostic copied", "Режим автора / управление списком" to "Author mode / manage list", "Импортировать благодарности?" to "Import credits?", "Текущий список будет заменён импортированным. Ничего не публикуется до отдельного нажатия кнопки публикации." to "The current list will be replaced by the imported list. Nothing is published until you press Publish.", "Отмена" to "Cancel", "Импортировать" to "Import", "Опубликовать изменения" to "Publish changes", "Файл слишком большой (максимум 512 КБ)" to "File is too large (512 KB maximum)", "Не удалось открыть файл" to "Could not open file", "Не удалось сохранить файл" to "Could not save file", "неверный файл" to "invalid file"),
            "uk" to mapOf("Благодарности" to "Подяки", "Копировать ошибку загрузки" to "Копіювати помилку завантаження", "Ошибка загрузки благодарностей" to "Помилка завантаження подяк", "Диагностика скопирована" to "Діагностику скопійовано", "Режим автора / управление списком" to "Режим автора / керування списком", "Импортировать благодарности?" to "Імпортувати подяки?", "Отмена" to "Скасувати", "Импортировать" to "Імпортувати", "Опубликовать изменения" to "Опублікувати зміни", "Не удалось открыть файл" to "Не вдалося відкрити файл", "Не удалось сохранить файл" to "Не вдалося зберегти файл"),
            "de" to mapOf("Благодарности" to "Danksagungen", "Копировать ошибку загрузки" to "Ladefehler kopieren", "Ошибка загрузки благодарностей" to "Fehler beim Laden der Danksagungen", "Диагностика скопирована" to "Diagnose kopiert", "Режим автора / управление списком" to "Autormodus / Liste verwalten", "Импортировать благодарности?" to "Danksagungen importieren?", "Отмена" to "Abbrechen", "Импортировать" to "Importieren", "Опубликовать изменения" to "Änderungen veröffentlichen", "Не удалось открыть файл" to "Datei konnte nicht geöffnet werden", "Не удалось сохранить файл" to "Datei konnte nicht gespeichert werden"),
            "fr" to mapOf("Благодарности" to "Remerciements", "Копировать ошибку загрузки" to "Copier l’erreur de chargement", "Ошибка загрузки благодарностей" to "Erreur de chargement des remerciements", "Диагностика скопирована" to "Diagnostic copié", "Режим автора / управление списком" to "Mode auteur / gérer la liste", "Импортировать благодарности?" to "Importer les remerciements ?", "Отмена" to "Annuler", "Импортировать" to "Importer", "Опубликовать изменения" to "Publier les modifications", "Не удалось открыть файл" to "Impossible d’ouvrir le fichier", "Не удалось сохранить файл" to "Impossible d’enregistrer le fichier"),
            "es" to mapOf("Благодарности" to "Agradecimientos", "Копировать ошибку загрузки" to "Copiar error de carga", "Ошибка загрузки благодарностей" to "Error al cargar agradecimientos", "Диагностика скопирована" to "Diagnóstico copiado", "Режим автора / управление списком" to "Modo autor / administrar lista", "Импортировать благодарности?" to "¿Importar agradecimientos?", "Отмена" to "Cancelar", "Импортировать" to "Importar", "Опубликовать изменения" to "Publicar cambios", "Не удалось открыть файл" to "No se pudo abrir el archivo", "Не удалось сохранить файл" to "No se pudo guardar el archivo"),
            "pl" to mapOf("Благодарности" to "Podziękowania", "Копировать ошибку загрузки" to "Kopiuj błąd ładowania", "Ошибка загрузки благодарностей" to "Błąd ładowania podziękowań", "Диагностика скопирована" to "Skopiowano diagnostykę", "Режим автора / управление списком" to "Tryb autora / zarządzanie listą", "Импортировать благодарности?" to "Zaimportować podziękowania?", "Отмена" to "Anuluj", "Импортировать" to "Importuj", "Опубликовать изменения" to "Opublikuj zmiany", "Не удалось открыть файл" to "Nie udało się otworzyć pliku", "Не удалось сохранить файл" to "Nie udało się zapisać pliku"),
            "pt-BR" to mapOf("Благодарности" to "Agradecimentos", "Копировать ошибку загрузки" to "Copiar erro de carregamento", "Ошибка загрузки благодарностей" to "Erro ao carregar agradecimentos", "Диагностика скопирована" to "Diagnóstico copiado", "Режим автора / управление списком" to "Modo autor / gerenciar lista", "Импортировать благодарности?" to "Importar agradecimentos?", "Отмена" to "Cancelar", "Импортировать" to "Importar", "Опубликовать изменения" to "Publicar alterações", "Не удалось открыть файл" to "Não foi possível abrir o arquivo", "Не удалось сохранить файл" to "Não foi possível salvar o arquivo"),
            "ru_pre1918" to mapOf("Благодарности" to "Благодарности", "Отмена" to "Отмѣна", "Импортировать" to "Импортировать", "Опубликовать изменения" to "Обнародовать измѣненія"),
            "cu" to mapOf("Благодарности" to "Благодарственныя писанія", "Отмена" to "Отложити", "Импортировать" to "Внести", "Опубликовать изменения" to "Обнародовати измѣненія"),
            "ru_chronicle" to mapOf("Благодарности" to "Летопись благодарений", "Отмена" to "Отменить указ", "Импортировать" to "Внести в летопись", "Опубликовать изменения" to "Обнародовать летопись")
        )
        return maps[language]?.get(value) ?: value
    }

    private fun blend(color: Int, target: Int, amount: Float): Int {
        fun channel(shift: Int) = (((color shr shift) and 255) * (1f - amount) + ((target shr shift) and 255) * amount).toInt().coerceIn(0, 255)
        return Color.rgb(channel(16), channel(8), channel(0))
    }

    private fun panel(color: Int, radius: Int = 20): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    private fun styleButton(button: Button, filled: Boolean = false) {
        button.isAllCaps = false
        button.textSize = 14f
        button.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        button.minHeight = dp(48)
        button.backgroundTintList = null
        button.background = panel(if (filled) paletteAccent else accentContainer, 16)
        button.setTextColor(if (filled) (if (darkMode) 0xFF21005D.toInt() else Color.WHITE) else paletteAccent)
        button.elevation = dp(1).toFloat()
        button.stateListAnimator = null
    }

    private fun stylePage() {
        root.setPadding(dp(20), dp(18), dp(20), dp(28))
        root.setBackgroundColor(pageSurface)
        content.setPadding(0, dp(8), 0, 0)
    }

    companion object {
        private const val DRAFT_KEY = "document_json"
        private const val REQUEST_IMPORT_JSON = 8201
        private const val REQUEST_EXPORT_JSON = 8202
        private const val MAX_CREDITS_BYTES = 512 * 1024
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(TextView(this).apply {
            text = localized("Благодарности"); textSize = 24f; typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setTextColor(primaryText); setPadding(0, 0, 0, dp(4))
        })
        note = TextView(this).apply { textSize = 12f; setTextColor(secondaryText); setPadding(0, dp(6), 0, dp(12)) }
        root.addView(note)
        copyDiagnosticButton = Button(this).apply {
            text = localized("Копировать ошибку загрузки")
            visibility = android.view.View.GONE
            setOnClickListener {
                val report = currentDiagnostic ?: return@setOnClickListener
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Ошибка загрузки благодарностей", report))
                android.widget.Toast.makeText(this@CreditsActivity, "Диагностика скопирована", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        styleButton(copyDiagnosticButton)
        root.addView(copyDiagnosticButton)
        val actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        actions.addView(Button(this).apply {
            text = localized("Режим автора / управление списком")
            setOnClickListener { authorLogin() }
        }.also { styleButton(it, true) })
        root.addView(actions)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(content)
        stylePage()
        setContentView(ScrollView(this).apply {
            setBackgroundColor(pageSurface)
            isFillViewport = true
            addView(root)
        })
        loadList()
    }

    override fun onPause() {
        // Last-chance synchronous save when the user leaves the credits screen.
        if (isAuthor) persistDraft()
        super.onPause()
    }

    override fun onDestroy() {
        if (isAuthor) persistDraft()
        authorToken = null
        io.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Android API; retained for compatibility with the Activity file picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_IMPORT_JSON -> importJson(uri)
            REQUEST_EXPORT_JSON -> exportJson(uri)
        }
    }

    private fun chooseImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
        }
        startActivityForResult(intent, REQUEST_IMPORT_JSON)
    }

    private fun chooseExport() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "credits.json")
        }
        startActivityForResult(intent, REQUEST_EXPORT_JSON)
    }

    private fun importJson(uri: Uri) {
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    require(out.size() <= MAX_CREDITS_BYTES) { "Файл слишком большой (максимум 512 КБ)" }
                }
                out.toByteArray()
            } ?: throw IllegalStateException("Не удалось открыть файл")
            val imported = JSONObject(String(bytes, Charsets.UTF_8))
            // sequence is assigned by the publisher; older exported drafts may omit it.
            if (!imported.has("sequence")) imported.put("sequence", 0)
            validateDocument(imported)
            AlertDialog.Builder(this).setTitle(localized("Импортировать благодарности?"))
                .setMessage(localized("Текущий список будет заменён импортированным. Ничего не публикуется до отдельного нажатия кнопки публикации."))
                .setNegativeButton(localized("Отмена"), null)
                .setPositiveButton(localized("Импортировать")) { _, _ ->
                    document = imported
                    persistDraft()
                    render()
                    note.text = localized("JSON импортирован и сохранён в черновик на устройстве. Нажми «Опубликовать изменения», чтобы отправить его в репозиторий.")
                }
                .show()
        } catch (e: Exception) {
            note.text = localized("Ошибка импорта JSON: ${e.message ?: ")неверный файл"}"
        }
    }

    private fun exportJson(uri: Uri) {
        try {
            validateDocument(document)
            contentResolver.openOutputStream(uri, "wt")?.use { it.write((document.toString(2) + "\n").toByteArray(Charsets.UTF_8)) }
                ?: throw IllegalStateException("Не удалось сохранить файл")
            note.text = localized("Текущий список экспортирован в JSON. Подпись в файл не включается.")
        } catch (e: Exception) {
            note.text = localized("Ошибка экспорта JSON: ${e.message ?: ")не удалось сохранить файл"}"
        }
    }

    private fun validateDocument(value: JSONObject) {
        val sequence = value.opt("sequence")
        require(sequence is Number && sequence.toDouble().isFinite() &&
            sequence.toDouble() == sequence.toLong().toDouble() && sequence.toLong() >= 0L) {
            "sequence должен быть целым числом не меньше нуля"
        }
        val categories = value.optJSONArray("categories") ?: throw IllegalArgumentException("Не найден массив categories")
        for (i in 0 until categories.length()) {
            val category = categories.optJSONObject(i) ?: throw IllegalArgumentException("Категория #${i + 1} имеет неверный формат")
            require(category.optString("title").isNotBlank()) { "У категории #${i + 1} нет названия" }
            val people = category.optJSONArray("people") ?: JSONArray()
            for (j in 0 until people.length()) {
                val categoryTitle = category.optString("title")
                val person = people.optJSONObject(j) ?: throw IllegalArgumentException("Участник #${j + 1} в категории «$categoryTitle» имеет неверный формат")
                require(person.optString("name").isNotBlank()) { "У участника #${j + 1} нет имени" }
                val links = person.optJSONArray("links") ?: JSONArray()
                for (k in 0 until links.length()) {
                    val link = links.optJSONObject(k) ?: throw IllegalArgumentException("Ссылка имеет неверный формат")
                    require(link.optString("url").startsWith("https://")) { "Разрешены только HTTPS-ссылки" }
                }
            }
        }
    }

    private fun loadList() {
        note.text = localized("Загружаем подписанный список…")
        io.execute {
            var loadError: String? = null
            val loaded = try { CreditsStore.load(this) } catch (e: Exception) { loadError = e.message; null }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (loaded == null) { note.text = localized("Не удалось загрузить список благодарностей: ${loadError ?: ")неизвестная ошибка"}"; return@runOnUiThread }
                // Keep a verified public fallback even if an old local draft is corrupt.
                publicDocument = JSONObject(loaded.doc.toString())
                currentDiagnostic = loaded.diagnostic?.let { "Goyda Player — диагностика загрузки списка благодарностей\\nИсточник: ${loaded.source}\\nВерсия списка: ${loaded.sequence}\\nПричина перехода на резервный список: $it" }
                copyDiagnosticButton.visibility = if (currentDiagnostic == null) android.view.View.GONE else android.view.View.VISIBLE
                // Public view always displays the freshly verified server/cache result.
                // A local author draft is restored only after explicit author login.
                if (!isAuthor) {
                    document = JSONObject(loaded.doc.toString())
                    note.text = if (loaded.diagnostic == null) "Источник: ${loaded.source}. Публичный список доступен только для просмотра." else "Источник: ${loaded.source}. Удалённый список не загрузился; показан резервный. Нажми «Копировать ошибку загрузки», чтобы отправить диагностику."
                }
                render()
            }
        }
    }

    private fun render() {
        content.removeAllViews()
        content.setBackgroundColor(Color.TRANSPARENT)
        val categories = sortedCategories()
        for (category in categories) {
            if (category.optBoolean("hidden", false) && !isAuthor) continue
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(10), dp(8))
                background = panel(accentContainer, 18)
            }
            header.addView(TextView(this).apply {
                text = category.optString("title") + if (category.optBoolean("hidden")) " (скрыта)" else ""
                textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(paletteAccent); setPadding(0, dp(4), 0, dp(4))
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (isAuthor) header.addView(Button(this).apply { text = localized("⋮"); setOnClickListener { categoryMenu(category) } }.also { styleButton(it) })
            content.addView(header)
            val people = category.optJSONArray("people") ?: JSONArray()
            for (i in 0 until people.length()) addPerson(people.getJSONObject(i), category, i)
            if (isAuthor) content.addView(Button(this).apply { text = localized("+ Добавить участника"); setOnClickListener { editPerson(category, null, -1) } }.also { styleButton(it) })
        }
        if (isAuthor) {
            content.addView(Button(this).apply { text = localized("+ Создать категорию"); setOnClickListener { editCategory(null) } }.also { styleButton(it) })
            content.addView(Button(this).apply { text = localized("Импортировать JSON"); setOnClickListener { chooseImport() } }.also { styleButton(it) })
            content.addView(Button(this).apply { text = localized("Экспортировать JSON"); setOnClickListener { chooseExport() } }.also { styleButton(it) })
            content.addView(Button(this).apply { text = if (isPublishing) "Публикуем…" else "Опубликовать изменения"; isEnabled = !isPublishing; setOnClickListener { publish() } }.also { styleButton(it, true) })
            content.addView(Button(this).apply { text = localized("Выйти из режима автора"); setOnClickListener { authorToken = null; isAuthor = false; remoteSha = null; render(); note.text = localized("Режим автора выключен.") } }.also { styleButton(it) })
        }
    }

    private fun addPerson(person: JSONObject, category: JSONObject, index: Int) {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = panel(cardSurface, 18)
            elevation = dp(1).toFloat()
        }
        val personName = TextView(this).apply {
            text = person.optString("name"); textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(primaryText)
        }
        block.addView(personName)
        val description = person.optString("description")
        if (description.isNotBlank()) block.addView(TextView(this).apply { text = description; textSize = 13f; setTextColor(secondaryText); setPadding(0, dp(5), 0, 0) })
        val noteText = person.optString("note")
        if (noteText.isNotBlank()) block.addView(TextView(this).apply { text = noteText; textSize = 12f; setTextColor(secondaryText); setPadding(0, dp(4), 0, 0) })
        val links = person.optJSONArray("links") ?: JSONArray()
        for (i in 0 until links.length()) {
            val link = links.optJSONObject(i) ?: continue
            val url = link.optString("url")
            if (!url.startsWith("https://")) continue
            block.addView(TextView(this).apply {
                text = link.optString("label", url); textSize = 13f; setTextColor(paletteAccent); setPadding(0, dp(6), 0, 0)
                setOnClickListener { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) { } }
            })
        }
        if (isAuthor) {
            block.addView(Button(this).apply { text = localized("Изменить участника"); setOnClickListener { editPerson(category, person, index) } }.also { styleButton(it) })
            block.addView(Button(this).apply { text = localized("Порядок участника"); setOnClickListener { personMenu(category, index) } }.also { styleButton(it) })
        }
        content.addView(block, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8); bottomMargin = dp(4) })
    }

    private fun authorLogin() {
        if (isAuthor) { render(); return }
        // Never open the editor against an empty document while the signed public list is still loading.
        if (publicDocument == null) {
            note.text = localized("Сначала дождись загрузки списка благодарностей. Повтори вход через секунду.")
            return
        }
        val input = EditText(this).apply {
            hint = "GitHub fine-grained token"
            setSingleLine(true)
            // Use an ordinary text input so Gboard keeps its full toolbar,
            // including Clipboard. The token is only held in memory.
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            isLongClickable = true
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this).setTitle(localized("Доступ автора")).setMessage(localized("Вставь GitHub-токен с правом Contents: Read and write для репозитория goyda-plaer. Токен используется только в памяти приложения и не сохраняется."))
            .setView(panel).setNegativeButton(localized("Отмена"), null).setPositiveButton(localized("Проверить")) { _, _ ->
                val token = input.text.toString().trim()
                if (token.isBlank()) return@setPositiveButton
                note.text = localized("Проверяем права GitHub…")
                io.execute {
                    val result = try { checkAuthor(token) } catch (e: Exception) { e.message ?: "Ошибка GitHub" }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (result == "OK") {
                            authorToken = token
                            isAuthor = true
                            val restored = restoreDraft()
                            note.text = if (restored) {
                                "Режим автора включён. Восстановлен локальный черновик — изменения сохранены на устройстве, но ещё не опубликованы."
                            } else {
                                "Режим автора включён. Изменения автоматически сохраняются в черновик на устройстве."
                            }
                            render()
                        }
                        else note.text = localized("Нет доступа автора: $result")
                    }
                }
            }.create()
        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
            input.requestFocus()
            input.post {
                input.requestFocus()
                val keyboard = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                keyboard.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        dialog.show()
    }

    private fun checkAuthor(token: String): String {
        // A repository collaborator is not automatically a credits editor.
        // Require the exact owner account supplied by the project owner.
        val account = request("GET", "https://api.github.com/user", token)
        val login = account.optString("login")
        if (!login.equals("bogdanpleshkov155-afk", ignoreCase = true)) {
            return "войти может только GitHub-аккаунт bogdanpleshkov155-afk"
        }
        val repo = request("GET", "https://api.github.com/repos/bogdanpleshkov155-afk/goyda-plaer", token)
        val permissions = repo.optJSONObject("permissions")
        if (permissions?.optBoolean("push") != true) return "у аккаунта нет права push в репозиторий"
        val file = request("GET", "https://api.github.com/repos/bogdanpleshkov155-afk/goyda-plaer/contents/app/src/main/assets/credits.json", token)
        remoteSha = file.optString("sha").takeIf { it.isNotBlank() }
        return if (remoteSha != null) "OK" else "не найден credits.json"
    }

    private fun publish() {
        val token = authorToken ?: return authorLogin()
        if (isPublishing) return
        try { validateDocument(document) } catch (e: Exception) { note.text = localized("Список не прошёл проверку: ${e.message}"); return }
        val snapshot = JSONObject(document.toString())
        isPublishing = true
        render()
        note.text = localized("Публикуем список…")
        io.execute {
            var publishedSequence = -1
            val result = try {
                val current = request("GET", "https://api.github.com/repos/bogdanpleshkov155-afk/goyda-plaer/contents/app/src/main/assets/credits.json", token)
                val sha = current.optString("sha").takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("GitHub не вернул SHA текущего файла")
                val encoded = current.optString("content").replace("\n", "").trim()
                val remoteSequence = if (encoded.isNotBlank()) {
                    val remoteBytes = Base64.decode(encoded, Base64.DEFAULT)
                    JSONObject(String(remoteBytes, Charsets.UTF_8)).optInt("sequence", 0)
                } else 0
                publishedSequence = maxOf(snapshot.optInt("sequence", 0), remoteSequence) + 1
                snapshot.put("sequence", publishedSequence)
                validateDocument(snapshot)
                val bytes = (snapshot.toString(2) + "\n").toByteArray(Charsets.UTF_8)
                val body = JSONObject().put("message", "Update credits list (sequence $publishedSequence)")
                    .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("sha", sha)
                request("PUT", "https://api.github.com/repos/bogdanpleshkov155-afk/goyda-plaer/contents/app/src/main/assets/credits.json", token, body)
                // A successful PUT only updates the private source. Do not clear the local draft
                // until Actions has published a matching JSON + valid signature to the public repo.
                if (waitForSignedPublication(publishedSequence)) "OK" else "PENDING"
            } catch (e: Exception) { e.message ?: "Ошибка публикации" }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                isPublishing = false
                if (result == "OK") {
                    document.put("sequence", maxOf(document.optInt("sequence", 0), publishedSequence))
                    clearDraft()
                    note.text = localized("Список опубликован и подпись проверена (версия $publishedSequence). Обновление доступно всем пользователям.")
                } else if (result == "PENDING") {
                    document.put("sequence", maxOf(document.optInt("sequence", 0), publishedSequence))
                    persistDraft()
                    note.text = localized("GitHub принял список (версия $publishedSequence), но публичная подпись ещё не появилась. Черновик сохранён на устройстве — он не потерян. Повтори публикацию позже.")
                } else note.text = localized("Не удалось опубликовать: $result. Черновик сохранён на устройстве.")
                render()
            }
        }
    }

    private fun waitForSignedPublication(expectedSequence: Int): Boolean {
        for (attempt in 0 until 12) {
            try {
                val stamp = "${System.currentTimeMillis()}_${attempt}"
                val jsonBytes = fetchPublicCredits("https://raw.githubusercontent.com/bogdanpleshkov155-afk/Goyda-credits/main/credits.json?v=$stamp")
                val signature = String(
                    fetchPublicCredits("https://raw.githubusercontent.com/bogdanpleshkov155-afk/Goyda-credits/main/credits.json.sig?v=$stamp"),
                    Charsets.UTF_8
                )
                if (CreditsStore.verify(jsonBytes, signature)) {
                    val sequence = JSONObject(String(jsonBytes, Charsets.UTF_8)).optInt("sequence", -1)
                    if (sequence >= expectedSequence) return true
                }
            } catch (_: Exception) {
                // Actions may still be signing or publishing; keep the draft until a later attempt.
            }
            if (attempt < 11) {
                try { Thread.sleep(2500L) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    private fun fetchPublicCredits(address: String): ByteArray {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10000
            connection.readTimeout = 10000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
            connection.setRequestProperty("Pragma", "no-cache")
            require(connection.url.protocol == "https" && connection.url.host == "raw.githubusercontent.com") {
                "Недоверенный адрес публичного списка"
            }
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${connection.responseCode}")
            }
            return connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    require(output.size() <= MAX_CREDITS_BYTES) { "Публичный список слишком большой" }
                }
                output.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun request(method: String, address: String, token: String, body: JSONObject? = null): JSONObject {
        val c = URL(address).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method; c.connectTimeout = 12000; c.readTimeout = 15000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json; charset=utf-8"); c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) } }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("GitHub HTTP $code: ${response.take(240)}")
            return if (response.isBlank()) JSONObject() else JSONObject(response)
        } finally { c.disconnect() }
    }

    private fun sortedCategories(): List<JSONObject> {
        val a = document.optJSONArray("categories") ?: JSONArray()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.sortedBy { it.optInt("order", 0) }
    }

    private fun saveCategories(list: List<JSONObject>) {
        val a = JSONArray()
        list.forEachIndexed { i, c -> c.put("order", i + 1); a.put(c) }
        document.put("categories", a)
        persistDraft()
        render()
    }

    /** Persist every author edit locally so leaving the tab or killing the app cannot lose it. */
    private fun persistDraft() {
        if (!isAuthor) return
        val saved = draftPrefs.edit().putString(DRAFT_KEY, document.toString()).commit()
        if (!saved) note.text = localized("ВНИМАНИЕ: не удалось сохранить черновик на устройстве.")
    }

    private fun restoreDraft(): Boolean {
        val raw = draftPrefs.getString(DRAFT_KEY, null)
        if (raw == null) {
            // A clean author session starts from the verified public list, never from an empty object or stale APK asset.
            val fallback = publicDocument
            document = if (fallback != null) JSONObject(fallback.toString()) else {
                val bundled = assets.open("credits.json").use { input ->
                    JSONObject(String(input.readBytes(), Charsets.UTF_8))
                }
                bundled
            }
            return false
        }
        return try {
            val draft = JSONObject(raw)
            validateDocument(draft)
            document = draft
            hasRestoredDraft = true
            true
        } catch (_: Exception) {
            // Discard the corrupt draft and immediately recover the last verified list.
            draftPrefs.edit().remove(DRAFT_KEY).commit()
            val fallback = publicDocument
            document = if (fallback != null) {
                JSONObject(fallback.toString())
            } else {
                val bundled = assets.open("credits.json").use { input ->
                    JSONObject(String(input.readBytes(), Charsets.UTF_8))
                }
                bundled
            }
            false
        }
    }

    private fun clearDraft() {
        draftPrefs.edit().remove(DRAFT_KEY).commit()
        hasRestoredDraft = false
    }

    private fun categoryMenu(category: JSONObject) {
        val options = arrayOf("Изменить название", if (category.optBoolean("hidden")) "Показать категорию" else "Скрыть категорию", "Переместить выше", "Переместить ниже", "Удалить категорию")
        AlertDialog.Builder(this).setTitle(category.optString("title")).setItems(options) { _, which ->
            val list = sortedCategories().toMutableList(); val index = list.indexOfFirst { it === category || it.optString("id") == category.optString("id") }
            when (which) {
                0 -> editCategory(category)
                1 -> { category.put("hidden", !category.optBoolean("hidden")); persistDraft(); render() }
                2, 3 -> if (index >= 0) { val target = (index + if (which == 2) -1 else 1).coerceIn(0, list.lastIndex); val item = list.removeAt(index); list.add(target, item); saveCategories(list) }
                4 -> AlertDialog.Builder(this).setMessage(localized("Удалить категорию вместе со всеми участниками?")).setNegativeButton(localized("Отмена"), null).setPositiveButton(localized("Удалить")) { _, _ ->
                    val updated = list.toMutableList()
                    if (index in updated.indices) updated.removeAt(index)
                    saveCategories(updated)
                }.show()
            }
        }.show()
    }


    private fun personMenu(category: JSONObject, index: Int) {
        AlertDialog.Builder(this).setTitle(localized("Порядок участника")).setItems(arrayOf("Переместить выше", "Переместить ниже")) { _, which ->
            val a = category.optJSONArray("people") ?: JSONArray()
            if (index !in 0 until a.length()) return@setItems
            val target = (index + if (which == 0) -1 else 1).coerceIn(0, a.length() - 1)
            if (target == index) return@setItems
            val items = (0 until a.length()).map { a.getJSONObject(it) }.toMutableList()
            val person = items.removeAt(index); items.add(target, person)
            val out = JSONArray(); items.forEach { out.put(it) }; category.put("people", out); persistDraft(); render()
        }.show()
    }

    private fun editCategory(existing: JSONObject?) {
        val field = EditText(this).apply { hint = "Название категории"; setText(existing?.optString("title") ?: "") }
        AlertDialog.Builder(this).setTitle(if (existing == null) "Новая категория" else "Изменить категорию").setView(field)
            .setNegativeButton(localized("Отмена"), null).setPositiveButton(localized("Сохранить")) { _, _ ->
                val title = field.text.toString().trim(); if (title.isBlank()) return@setPositiveButton
                if (existing == null) { val list = sortedCategories().toMutableList(); list.add(JSONObject().put("id", "category_${System.currentTimeMillis()}").put("title", title).put("hidden", false).put("people", JSONArray())); saveCategories(list) }
                else { existing.put("title", title); persistDraft(); render() }
            }.show()
    }

    private fun editPerson(category: JSONObject, existing: JSONObject?, index: Int) {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, dp(20), 0) }
        fun field(hintText: String, value: String): EditText = EditText(this).apply { hint = hintText; setText(value) }.also { panel.addView(it) }
        val name = field("Имя", existing?.optString("name") ?: "")
        val description = field("Описание / роль", existing?.optString("description") ?: "")
        val noteField = field("Примечание", existing?.optString("note") ?: "")
        val linksField = field("Ссылки: подпись | https://адрес (каждая с новой строки)", existing?.optJSONArray("links")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.joinToString("\n") { it.optString("label") + " | " + it.optString("url") } } ?: "")
        AlertDialog.Builder(this).setTitle(if (existing == null) "Добавить участника" else "Редактировать участника").setView(panel)
            .setNegativeButton(localized("Отмена"), null).setNeutralButton(if (existing == null) "" else "Удалить") { _, _ ->
                val a = category.optJSONArray("people") ?: JSONArray()
                val out = JSONArray(); for (i in 0 until a.length()) if (i != index) out.put(a.get(i)); category.put("people", out); persistDraft(); render()
            }.setPositiveButton(localized("Сохранить")) { _, _ ->
                val n = name.text.toString().trim(); if (n.isBlank()) return@setPositiveButton
                val links = JSONArray()
                linksField.text.toString().lines().map { it.trim() }.filter { it.isNotBlank() }.forEach { line ->
                    val parts = line.split("|", limit = 2); if (parts.size == 2 && parts[1].trim().startsWith("https://")) links.put(JSONObject().put("label", parts[0].trim()).put("url", parts[1].trim()))
                }
                val person = (existing ?: JSONObject()).put("name", n).put("description", description.text.toString().trim()).put("note", noteField.text.toString().trim()).put("links", links)
                val a = category.optJSONArray("people") ?: JSONArray(); val out = JSONArray(); for (i in 0 until a.length()) out.put(a.get(i))
                if (existing == null) out.put(person) else if (index in 0 until out.length()) out.put(index, person)
                category.put("people", out); persistDraft(); render()
            }.show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
