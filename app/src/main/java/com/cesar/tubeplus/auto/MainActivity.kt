package com.cesar.tubeplus.auto

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.load
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var tvNowPlaying: TextView
    private lateinit var etSearch: EditText
    private lateinit var btnVoice: ImageButton
    private lateinit var btnSearch: Button
    private lateinit var listResults: ListView

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val results = mutableListOf<StreamInfoItem>()
    private lateinit var adapter: VideoAdapter

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                etSearch.setText(spoken)
                doSearch()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        NewPipe.init(SimpleOkHttpDownloader(), Localization("es", "PE"))

        playerView = findViewById(R.id.playerView)
        tvNowPlaying = findViewById(R.id.tvNowPlaying)
        etSearch = findViewById(R.id.etSearch)
        btnVoice = findViewById(R.id.btnVoice)
        btnSearch = findViewById(R.id.btnSearch)
        listResults = findViewById(R.id.listResults)

        player = ExoPlayer.Builder(this).build()
        playerView.player = player

        adapter = VideoAdapter(results)
        listResults.adapter = adapter

        btnVoice.setOnClickListener { startVoiceSearch() }
        btnSearch.setOnClickListener { doSearch() }
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                doSearch()
                true
            } else false
        }

        listResults.setOnItemClickListener { _, _, position, _ ->
            if (position in results.indices) {
                playVideo(results[position])
            }
        }
    }

    private fun startVoiceSearch() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale("es", "PE"))
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Di el nombre de la canción o video")
        }
        try {
            voiceLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Búsqueda por voz no disponible en este equipo", Toast.LENGTH_SHORT).show()
        }
    }

    private fun doSearch() {
        val query = etSearch.text.toString().trim()
        if (query.isEmpty()) return

        tvNowPlaying.text = "Buscando: $query..."
        uiScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    val extractor = ServiceList.YouTube.getSearchExtractor(query)
                    extractor.fetchPage()
                    extractor.initialPage.items.filterIsInstance<StreamInfoItem>()
                }
                results.clear()
                results.addAll(items)
                adapter.notifyDataSetChanged()
                tvNowPlaying.text = if (items.isNotEmpty()) {
                    "${items.size} resultados. Toca uno para reproducir."
                } else {
                    "Sin videos encontrados para: $query"
                }
            } catch (e: Exception) {
                tvNowPlaying.text = "Error: ${e.javaClass.simpleName} - ${e.message}"
            }
        }
    }

    private fun playVideo(item: StreamInfoItem) {
        tvNowPlaying.text = "Cargando: ${item.name}..."
        uiScope.launch {
            try {
                val (streamUrl, diagErrors) = withContext(Dispatchers.IO) {
                    val extractor = ServiceList.YouTube.getStreamExtractor(item.url)
                    extractor.fetchPage()

                    val muxed = try {
                        extractor.videoStreams
                            .filter { it.isUrl }
                            .sortedBy { it.height }
                    } catch (_: Exception) { emptyList() }
                    val bestMuxed = muxed.firstOrNull { it.height >= 360 }?.content
                        ?: muxed.lastOrNull()?.content

                    val hls = try {
                        extractor.hlsUrl?.takeIf { it.isNotBlank() }
                    } catch (_: Exception) { null }

                    val audio = try {
                        extractor.audioStreams
                            .filter { it.isUrl }
                            .maxByOrNull { it.averageBitrate }?.content
                    } catch (_: Exception) { null }

                    val errText = extractor.errors.joinToString("\n") {
                        "${it.javaClass.simpleName}: ${it.message}"
                    }

                    Pair(bestMuxed ?: hls ?: audio, errText)
                }

                if (streamUrl != null) {
                    player.setMediaItem(MediaItem.fromUri(android.net.Uri.parse(streamUrl.toString())))
                    player.prepare()
                    player.play()
                    tvNowPlaying.text = item.name
                } else {
                    tvNowPlaying.text = "Sin stream"
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle("Sin stream (detalle real)")
                        .setMessage(diagErrors.ifBlank { "La lista de streams vino vacía sin excepción." })
                        .setPositiveButton("OK", null)
                        .show()
                }
            } catch (e: Exception) {
                val fullError = "${e.javaClass.simpleName}: ${e.message}\n\n${e.cause?.let { "Causa: ${it.javaClass.simpleName}: ${it.message}\n\n" } ?: ""}${e.stackTraceToString().take(800)}"
                tvNowPlaying.text = "Error al cargar (toca aquí para ver completo)"
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Detalle del error")
                    .setMessage(fullError)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
        player.release()
    }

    inner class VideoAdapter(private val items: List<StreamInfoItem>) : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@MainActivity)
                .inflate(R.layout.item_video, parent, false)
            val item = items[position]

            val ivThumb = view.findViewById<ImageView>(R.id.ivThumb)
            val tvTitle = view.findViewById<TextView>(R.id.tvTitle)
            val tvChannel = view.findViewById<TextView>(R.id.tvChannel)

            tvTitle.text = item.name
            tvChannel.text = item.uploaderName ?: ""

            val thumbUrl = item.thumbnails.firstOrNull()?.url
            if (!thumbUrl.isNullOrEmpty()) {
                ivThumb.load(thumbUrl)
            } else {
                ivThumb.setImageDrawable(null)
            }
            return view
        }
    }
}

class SimpleOkHttpDownloader : Downloader() {
    private val client = OkHttpClient.Builder()
        .readTimeout(30, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()

    private val defaultUserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

    override fun execute(request: org.schabi.newpipe.extractor.downloader.Request): Response {
        val builder = Request.Builder().url(request.url())

        var hasUserAgent = false
        request.headers().forEach { (key, values) ->
            if (key.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
            values.forEach { value -> builder.addHeader(key, value) }
        }
        if (!hasUserAgent) {
            builder.header("User-Agent", defaultUserAgent)
        }

        val data = request.dataToSend()
        val method = request.httpMethod()
        val body = when {
            data != null -> data.toRequestBody()
            method == "POST" || method == "PUT" -> ByteArray(0).toRequestBody()
            else -> null
        }
        builder.method(method, body)

        val res = client.newCall(builder.build()).execute()
        return try {
            Response(
                res.code,
                res.message,
                res.headers.toMultimap(),
                res.body?.string(),
                res.request.url.toString()
            )
        } finally {
            res.close()
        }
    }
}
