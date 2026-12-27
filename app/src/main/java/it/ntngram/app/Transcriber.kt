package it.ntngram.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.staticCompositionLocalOf
import it.ntngram.app.cohere.CohereModel
import it.ntngram.app.tdlib.Diag
import it.ntngram.app.tdlib.Media
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteOrder
import java.util.concurrent.Executors

// Trascrive i vocali sul telefono con Cohere Transcribe. Il modello (circa 470 MB, in due file) non sta
// nell'APK: si scarica la prima volta che si tocca "Trascrivi". Le trascrizioni restano salvate.
class Transcriber(private val context: Context, private val cipher: LocalCipher) {

    sealed interface ModelState {
        data object Missing : ModelState
        data class Downloading(val progress: Float) : ModelState
        data object Ready : ModelState
    }

    sealed interface Result {
        data object Running : Result
        // audioSeconds e millis servono a misurare la velocità: 0 per i testi ritrovati dopo un riavvio.
        data class Done(val text: String, val audioSeconds: Int, val millis: Long) : Result
        data class Failed(val message: String) : Result
    }

    // I testi sono cifrati (vedi LocalCipher).
    private val prefs = context.getSharedPreferences("trascrizioni", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "cohere")
    private val choices = context.getSharedPreferences("trascrizione_scelte", Context.MODE_PRIVATE)

    // Lingua e pulizia dell'audio scelte in Impostazioni › Trascrizione.
    // Le prime versioni usavano Whisper: il suo modello non serve più e si libera lo spazio.
    init {
        if (choices.contains("modello")) choices.edit().remove("modello").apply()
        File(context.filesDir, "whisper").deleteRecursively()
    }

    private val _language = MutableStateFlow(choices.getString("lingua", "it").orEmpty().ifEmpty { "it" })
    val language: StateFlow<String> = _language.asStateFlow()

    private val _clean = MutableStateFlow(choices.getBoolean("pulizia", true))
    val clean: StateFlow<Boolean> = _clean.asStateFlow()

    fun setLanguage(code: String) {
        choices.edit().putString("lingua", code).apply()
        _language.value = code
    }

    fun setClean(value: Boolean) {
        choices.edit().putBoolean("pulizia", value).apply()
        _clean.value = value
    }

    private fun fileOf(part: ModelFile) = File(dir, part.name)
    private fun partialOf(part: ModelFile) = File(dir, "${part.name}.part")
    private fun downloaded() = TranscriptionModel.files.all { fileOf(it).exists() }

    private val _model = MutableStateFlow<ModelState>(if (downloaded()) ModelState.Ready else ModelState.Missing)
    val model: StateFlow<ModelState> = _model.asStateFlow()

    // Le trascrizioni si tengono 30 giorni: poi spariscono (e si possono rifare dal vocale).
    init {
        val now = System.currentTimeMillis()
        val edit = prefs.edit()
        // Nelle prime versioni erano legate a un numero che cambia a ogni avvio ("f…"): potevano comparire
        // sotto un altro vocale. Non si può sapere di chi fossero, quindi si tolgono.
        prefs.all.keys.filter { it.startsWith("f") || it.startsWith("t") }.forEach { edit.remove(it) }
        prefs.all.keys.filter { it.startsWith("v") }.forEach { key ->
            if (now - prefs.getLong("d${key.drop(1)}", 0L) > KEEP_MS) edit.remove(key).remove("d${key.drop(1)}")
        }
        edit.apply()
        cipher.convert(prefs) { it.startsWith("v") }
    }

    private val _results = MutableStateFlow(
        prefs.all.mapNotNull { (key, value) ->
            val text = if (key.startsWith("v") && value is String) cipher.open(value) else null
            text?.let { key.drop(1) to Result.Done(it, 0, 0) as Result }
        }.toMap(),
    )
    val results: StateFlow<Map<String, Result>> = _results.asStateFlow()

    // Download, caricamento e trascrizione passano da un thread solo: il modello non ammette
    // due usi insieme, e così un vocale alla volta usa tutti i processori.
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "ntn-trascrizione") }
    private val handler = Handler(Looper.getMainLooper())
    private var loaded: CohereModel? = null
    private val unload = Runnable { worker.execute { closeModel() } }

    // L'ultimo errore dello scarico del modello fatto da Impostazioni; null se è andato bene.
    private val _downloadError = MutableStateFlow<String?>(null)
    val downloadError: StateFlow<String?> = _downloadError.asStateFlow()

    // Quanto pesa il modello sul telefono: i file finiti e quelli scaricati a metà.
    fun modelBytes(): Long = TranscriptionModel.files.sumOf { fileOf(it).length() + partialOf(it).length() }

    // Scarica il modello senza trascrivere niente (Impostazioni › Trascrizione).
    fun downloadModel() {
        if (_model.value is ModelState.Downloading) return
        _downloadError.value = null
        if (!processorSupported) {
            _downloadError.value = tr(R.string.processore_non_adatto)
            return
        }
        // Stato subito, perché il lavoro parte sul thread dedicato e potrebbe aspettare un altro vocale.
        _model.value = ModelState.Downloading(0f)
        worker.execute {
            try {
                if (!downloaded()) download()
                _model.value = ModelState.Ready
            } catch (e: Exception) {
                Diag.log("Trascrizione: scarico non riuscito ${e.javaClass.simpleName} ${e.message.orEmpty()}")
                _downloadError.value = e.message ?: e.javaClass.simpleName
            }
        }
    }

    // Toglie il modello (e l'eventuale scarico a metà) per liberare spazio.
    fun deleteModel() {
        worker.execute {
            closeModel()
            deleteFiles()
            _model.value = ModelState.Missing
            Diag.log("Trascrizione: modello eliminato")
        }
    }

    // Toglie tutte le trascrizioni (Dati e memoria, "Esci"). Il modello resta.
    fun clearTranscriptions() {
        prefs.edit().clear().putBoolean(LocalCipher.SEALED, true).apply()
        _results.update { current -> current.filterValues { it == Result.Running } }
    }

    fun transcribe(key: String, path: String) {
        if (_results.value[key] == Result.Running) return
        _results.update { it + (key to Result.Running) }
        worker.execute {
            val result = try {
                run(path)
            } catch (e: Exception) {
                Diag.log("Trascrizione: errore ${e.javaClass.simpleName} ${e.message.orEmpty()}")
                Result.Failed(e.message ?: e.javaClass.simpleName)
            }
            // Il modello resta in memoria un paio di minuti, poi si libera.
            handler.removeCallbacks(unload)
            handler.postDelayed(unload, IDLE_MS)
            if (result is Result.Done && !key.startsWith("#")) {
                prefs.edit().putString("v$key", cipher.seal(result.text)).putLong("d$key", System.currentTimeMillis()).apply()
            }
            _results.update { it + (key to result) }
        }
    }

    private fun run(path: String): Result {
        val model = ensureModel()
        val decodeStart = System.nanoTime()
        val decoded = decodeTo16k(path)
        val samples = if (_clean.value) cleanAudio(decoded) else decoded
        val decodeMs = (System.nanoTime() - decodeStart) / 1_000_000
        val seconds = samples.size / 16_000
        if (samples.isEmpty()) return Result.Failed(tr(R.string.audio_vuoto))
        // Nel silenzio assoluto il modello inventa una frase: meglio dire che non c'è testo.
        if (samples.none { Math.abs(it) > 0.001f }) return Result.Done("", seconds, 0)
        val start = System.nanoTime()
        val text = model.transcribe(samples, _language.value) ?: return Result.Failed(tr(R.string.trascrizione_non_riuscita))
        val millis = (System.nanoTime() - start) / 1_000_000
        Diag.log("Trascrizione: vocale di $seconds s, decodifica $decodeMs ms, modello $millis ms con $threads thread")
        return Result.Done(text, seconds, millis)
    }

    // Quanti processori usare: si decide una volta, al caricamento del modello.
    private val threads = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 6)

    private fun ensureModel(): CohereModel {
        loaded?.let { return it }
        // Prima dello scarico: su questi telefoni la libreria farebbe chiudere l'app.
        if (!processorSupported) throw IOException(tr(R.string.processore_non_adatto))
        if (!downloaded()) download()
        // Un modello già sul telefono si controlla una volta per avvio dell'app.
        for (part in TranscriptionModel.files) {
            if (part.name in verified) continue
            if (sha256(fileOf(part)) != part.sha256) {
                fileOf(part).delete()
                _model.value = ModelState.Missing
                Diag.log("Trascrizione: ${part.name} non ha l'impronta attesa, eliminato")
                throw IOException(tr(R.string.il_modello_sul_telefono_non))
            }
            verified += part.name
        }
        val start = System.nanoTime()
        val (text, audio) = TranscriptionModel.files.map { fileOf(it) }
        val model = CohereModel.load(text, audio, threads)
        if (model == null) {
            // I file hanno l'impronta giusta, quindi non si buttano: può mancare la memoria.
            Diag.log("Trascrizione: modello non caricato")
            throw IOException(tr(R.string.modello_non_valido_riprova))
        }
        Diag.log("Trascrizione: modello caricato in ${(System.nanoTime() - start) / 1_000_000} ms (${CohereModel.systemInfo().trim()})")
        _model.value = ModelState.Ready
        loaded = model
        return model
    }

    // I file che hanno già passato il controllo dell'impronta in questo avvio dell'app (solo dal thread dedicato).
    private val verified = mutableSetOf<String>()

    private fun deleteFiles() {
        TranscriptionModel.files.forEach {
            fileOf(it).delete()
            partialOf(it).delete()
        }
        verified.clear()
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun closeModel() {
        loaded?.close()
        loaded = null
    }

    // Scarica da Hugging Face i file che mancano. Se si interrompe, la volta dopo riparte da dove era.
    private fun download() {
        dir.mkdirs()
        _model.value = ModelState.Downloading(0f)
        Diag.log("Trascrizione: scarico il modello")
        try {
            var before = 0L
            for (part in TranscriptionModel.files) {
                if (!fileOf(part).exists()) download(part, before)
                before += part.bytes
            }
        } catch (e: Exception) {
            // Il parziale resta, per riprendere.
            _model.value = ModelState.Missing
            throw e
        }
    }

    // before: quanto pesano i file che vengono prima, per una percentuale unica.
    private fun download(part: ModelFile, before: Long) {
        val partial = partialOf(part)
        var resume = partial.length()
        var connection = open(part, resume)
        if (connection.responseCode == 416) {
            // Il file parziale non combacia con quello sul server: si riparte da capo.
            connection.disconnect()
            partial.delete()
            resume = 0
            connection = open(part, 0)
        }
        try {
            val code = connection.responseCode
            if (code != 200 && code != 206) throw IOException(tr(R.string.scaricamento_non_riuscito_errore, code))
            val append = code == 206
            var written = if (append) resume else 0L
            var lastUpdate = 0L
            connection.inputStream.use { input ->
                FileOutputStream(partial, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        written += n
                        val now = System.currentTimeMillis()
                        if (now - lastUpdate > 250) {
                            lastUpdate = now
                            _model.value = ModelState.Downloading(((before + written).toFloat() / TranscriptionModel.bytes).coerceAtMost(1f))
                        }
                    }
                }
            }
            if (written < part.bytes) throw IOException(tr(R.string.scaricamento_interrotto))
            // Prima di usarlo si controlla che sia proprio il file atteso: altrimenti si butta.
            if (sha256(partial) != part.sha256) {
                partial.delete()
                throw IOException(tr(R.string.il_file_scaricato_non_e))
            }
            if (!partial.renameTo(fileOf(part))) throw IOException(tr(R.string.non_salvo_modello))
            verified += part.name
            Diag.log("Trascrizione: scaricato ${part.name} (${written / 1_000_000} MB)")
        } finally {
            connection.disconnect()
        }
    }

    private fun open(part: ModelFile, resume: Long): HttpURLConnection {
        val connection = URL(TranscriptionModel.urlOf(part)).openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        if (resume > 0) connection.setRequestProperty("Range", tr(R.string.bytes, resume))
        connection.connect()
        return connection
    }

    companion object {
        const val LLAMA_CPP_VERSION = "1.2.0"
        private const val IDLE_MS = 120_000L
        private const val KEEP_MS = 30L * 24 * 3_600_000L
    }
}

// La libreria è compilata con istruzioni che i processori meno recenti non hanno (vedi CMakeLists.txt di cohere).
// Se l'elenco non si può leggere si prova comunque.
private val processorSupported: Boolean by lazy {
    val features = runCatching {
        File("/proc/cpuinfo").useLines { lines -> lines.firstOrNull { it.startsWith("Features") } }
    }.getOrNull()?.substringAfter(':')?.trim()?.split(' ')
    features == null || features.containsAll(listOf("asimdhp", "asimddp", "i8mm"))
}

// Un file del modello: nome, peso e impronta SHA-256 per controllarlo.
class ModelFile(val name: String, val bytes: Long, val sha256: String)

// Il modello usato per trascrivere, a una versione fissa del deposito su Hugging Face.
object TranscriptionModel {
    const val TITLE = "Cohere Transcribe 2.0 Nano"
    const val REPOSITORY = "https://huggingface.co/ggml-org/cohere-transcribe-2.0-nano-GGUF"
    private const val REVISION = "b136349f147af4160b079e667e00601eda37a4a8"

    // Prima la parte che scrive il testo, poi quella che ascolta l'audio: l'ordine conta (vedi ensureModel).
    val files = listOf(
        ModelFile("cohere-transcribe-2.0-nano-Q8_0.gguf", 89_564_544, "f74c2d3aad7fd4d21a35d4f073c52f773174f23f08e45714310defbc5ca711b7"),
        ModelFile("mmproj-cohere-transcribe-2.0-nano-Q8_0.gguf", 383_457_888, "8d63b09ac86cea21f190e35a3e7dabd0a1357499590fa9c7984c6e72c51ef90c"),
    )
    val bytes = files.sumOf { it.bytes }
    val sizeLabel: String get() = tr(R.string.circa_470_mb)

    fun urlOf(file: ModelFile) = "$REPOSITORY/resolve/$REVISION/${file.name}"
}

// Le lingue tra cui scegliere: "auto" lascia decidere al modello.
val TranscriptionLanguages = listOf(
    tr(R.string.italiano) to "it",
    tr(R.string.automatica) to "auto",
    tr(R.string.inglese) to "en",
    tr(R.string.francese) to "fr",
    tr(R.string.spagnolo) to "es",
    tr(R.string.tedesco) to "de",
    tr(R.string.portoghese) to "pt",
)

// Prepara l'audio per il modello: porta il volume a un livello costante (senza amplificare troppo il
// rumore di fondo) e accorcia i silenzi lunghi, che spesso fanno inventare parole al modello.
internal fun cleanAudio(input: FloatArray): FloatArray {
    if (input.size < 16_000) return input
    val frame = 320 // 20 ms a 16 kHz
    val frames = input.size / frame
    val rms = FloatArray(frames) { f ->
        var sum = 0.0
        for (i in f * frame until (f + 1) * frame) sum += input[i] * input[i]
        Math.sqrt(sum / frame).toFloat()
    }
    val sorted = rms.sortedArray()
    val loud = sorted[(frames * 0.95f).toInt().coerceAtMost(frames - 1)]
    if (loud < 0.002f) return input
    // Silenzio: sotto un decimo del livello del parlato (ma mai sotto una soglia minima).
    val threshold = maxOf(0.004f, loud * 0.1f)
    val out = ArrayList<Float>(input.size)
    var quietRun = 0
    val keepQuiet = 15 // 300 ms di pausa si lasciano
    val dropAfter = 40 // pause oltre 800 ms si accorciano
    for (f in 0 until frames) {
        val quiet = rms[f] < threshold
        quietRun = if (quiet) quietRun + 1 else 0
        if (quiet && quietRun > dropAfter) continue
        if (quiet && quietRun > keepQuiet && out.isEmpty()) continue
        for (i in f * frame until (f + 1) * frame) out.add(input[i])
    }
    var result = out.toFloatArray()
    if (result.isEmpty()) return input
    // Volume: il picco (95° percentile dei picchi) a circa 0,7, con amplificazione al massimo 8 volte.
    var peak = 0f
    for (v in result) peak = maxOf(peak, Math.abs(v))
    if (peak > 0.0001f) {
        val gain = (0.7f / peak).coerceIn(0.5f, 8f)
        result = FloatArray(result.size) { (result[it] * gain).coerceIn(-1f, 1f) }
    }
    return result
}

// A quale vocale appartiene una trascrizione: il codice fisso di Telegram. Un vocale non ancora inviato
// non ce l'ha: vale solo fino alla chiusura dell'app ("#…") e non si salva.
val Media.transcriptKey: String get() = uniqueId.ifEmpty { "#$fileId" }

val LocalTranscriber = staticCompositionLocalOf<Transcriber> {
    error(tr(R.string.il_trascrittore_non_e_stato))
}

// Decodifica un vocale (Ogg Opus di Telegram) in campioni mono a 16 kHz tra -1 e 1,
// il formato che vuole il modello.
internal fun decodeTo16k(path: String): FloatArray {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(path)
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val candidate = extractor.getTrackFormat(i)
            if (candidate.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                extractor.selectTrack(i)
                format = candidate
                break
            }
        }
        if (format == null) throw IOException(tr(R.string.nel_file_non_c_e))
        var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        val chunks = ArrayList<ShortArray>()
        var total = 0
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    out >= 0 -> {
                        val buffer = codec.getOutputBuffer(out)!!
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val shorts = ShortArray(info.size / 2)
                        buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                        chunks.add(shorts)
                        total += shorts.size
                        codec.releaseOutputBuffer(out, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val changed = codec.outputFormat
                        sampleRate = changed.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = changed.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }

        // Un canale solo: media dei canali.
        val frames = total / channels
        val mono = FloatArray(frames)
        var position = 0
        var frame = 0
        for (chunk in chunks) {
            for (value in chunk) {
                if (frame >= frames) break
                mono[frame] += value / 32768f / channels
                position++
                if (position == channels) {
                    position = 0
                    frame++
                }
            }
        }
        return resampleTo16k(mono, sampleRate)
    } finally {
        extractor.release()
    }
}

// Porta i campioni a 16 kHz facendo la media di quelli che cadono nello stesso intervallo.
internal fun resampleTo16k(input: FloatArray, sampleRate: Int): FloatArray {
    if (sampleRate == 16_000) return input
    val ratio = sampleRate / 16_000.0
    val outLength = (input.size / ratio).toInt()
    val out = FloatArray(outLength)
    for (i in 0 until outLength) {
        val from = (i * ratio).toInt()
        val to = minOf(input.size, maxOf(from + 1, ((i + 1) * ratio).toInt()))
        var sum = 0f
        for (j in from until to) sum += input[j]
        out[i] = sum / (to - from)
    }
    return out
}
