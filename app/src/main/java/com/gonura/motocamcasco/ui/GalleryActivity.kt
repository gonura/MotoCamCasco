package com.gonura.motocamcasco.ui

import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.gonura.motocamcasco.databinding.ActivityGalleryBinding
import com.gonura.motocamcasco.databinding.ItemVideoBinding
import com.gonura.motocamcasco.service.RecordingService
import com.gonura.motocamcasco.sync.AutoSyncWorker
import com.gonura.motocamcasco.sync.CloudSyncManager
import com.gonura.motocamcasco.sync.CloudSyncPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RecordedVideoItem(
    val uri: Uri,
    val name: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val dateAddedSec: Long,
    val dataPath: String?
)

class GalleryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGalleryBinding
    private lateinit var syncPrefs: CloudSyncPreferences
    private val items = mutableListOf<RecordedVideoItem>()
    private lateinit var adapter: VideoAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        syncPrefs = CloudSyncPreferences(this)
        binding.btnBack.setOnClickListener { finish() }
        binding.btnSyncVideosNow.setOnClickListener { triggerSyncNow() }
        binding.tvVideoSyncStatus.text = syncPrefs.getLastSyncSummary()

        adapter = VideoAdapter(
            onPlay = ::playVideo,
            onShare = ::shareVideo,
            onDelete = ::confirmDelete
        )
        binding.recyclerVideos.layoutManager = LinearLayoutManager(this)
        binding.recyclerVideos.adapter = adapter

        observeSyncProgress()
        loadVideos()
    }

    private fun triggerSyncNow() {
        val cfg = syncPrefs.loadConfig()
        if (!cfg.hasServerConfigured) {
            Toast.makeText(
                this,
                "Configura la IP/URL de tu servidor en el botón Ajustes (engranaje)",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (cfg.wifiOnly && !CloudSyncManager.isOnWifiOrUnmetered(this)) {
            val msg = "Esperando conexión Wi-Fi para sincronizar"
            binding.tvVideoSyncStatus.text = msg
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            return
        }
        binding.tvVideoSyncStatus.text = "Sincronizando en segundo plano..."
        AutoSyncWorker.enqueueImmediate(this, forceManual = true)
        Toast.makeText(this, "Sincronización iniciada en segundo plano", Toast.LENGTH_SHORT).show()
    }

    private fun observeSyncProgress() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CloudSyncManager.progress.collect { p ->
                    if (p.isSyncing) {
                        binding.progressVideoSync.visibility = View.VISIBLE
                        binding.progressVideoSync.isIndeterminate = p.totalPending == 0
                        binding.progressVideoSync.progress = p.filePercent
                        binding.tvVideoSyncStatus.text = p.statusLine
                        binding.btnSyncVideosNow.isEnabled = false
                    } else {
                        binding.progressVideoSync.visibility = View.GONE
                        binding.btnSyncVideosNow.isEnabled = true
                        binding.tvVideoSyncStatus.text = syncPrefs.getLastSyncSummary()
                        loadVideos()
                    }
                }
            }
        }
    }

    private fun loadVideos() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) { queryRecordedVideos() }
            val synced = syncPrefs.getSyncedFiles()
            items.clear()
            items.addAll(loaded)
            adapter.submitList(items.toList(), synced)
            binding.tvVideoCount.text = "${items.size} videos"
            binding.tvEmptyGallery.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun queryRecordedVideos(): List<RecordedVideoItem> {
        val list = mutableListOf<RecordedVideoItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATA
        )

        val selection: String
        val selectionArgs: Array<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
            selectionArgs = arrayOf("%MotoCamCasco%")
        } else {
            selection = "${MediaStore.Video.Media.DATA} LIKE ?"
            selectionArgs = arrayOf("%MotoCamCasco%")
        }

        val sortOrder = "${MediaStore.Video.Media.DATE_ADDED} DESC"
        try {
            contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                val dataCol = cursor.getColumnIndex(MediaStore.Video.Media.DATA)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    list.add(
                        RecordedVideoItem(
                            uri = uri,
                            name = cursor.getString(nameCol) ?: "Video.mp4",
                            durationMs = cursor.getLong(durCol),
                            sizeBytes = cursor.getLong(sizeCol),
                            dateAddedSec = cursor.getLong(dateCol),
                            dataPath = if (dataCol >= 0) cursor.getString(dataCol) else null
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    private fun playVideo(item: RecordedVideoItem) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(item.uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "No hay reproductor de video disponible", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareVideo(item: RecordedVideoItem) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, item.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Compartir grabación"))
    }

    private fun confirmDelete(item: RecordedVideoItem) {
        AlertDialog.Builder(this)
            .setTitle("Eliminar video")
            .setMessage("¿Eliminar ${item.name}?")
            .setPositiveButton("Eliminar") { _, _ ->
                try {
                    contentResolver.delete(item.uri, null, null)
                    loadVideos()
                } catch (_: Exception) {
                    Toast.makeText(this, "No se pudo eliminar el archivo", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private inner class VideoAdapter(
        private val onPlay: (RecordedVideoItem) -> Unit,
        private val onShare: (RecordedVideoItem) -> Unit,
        private val onDelete: (RecordedVideoItem) -> Unit
    ) : RecyclerView.Adapter<VideoAdapter.Holder>() {

        private var data: List<RecordedVideoItem> = emptyList()
        private var syncedNames: Set<String> = emptySet()
        private val dateFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())

        fun submitList(newList: List<RecordedVideoItem>, synced: Set<String>) {
            data = newList
            syncedNames = synced
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val binding = ItemVideoBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(binding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(data[position])
        }

        override fun getItemCount(): Int = data.size

        inner class Holder(private val b: ItemVideoBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: RecordedVideoItem) {
                b.tvName.text = item.name
                b.ivVideoSynced.visibility = if (syncedNames.contains(item.name)) View.VISIBLE else View.GONE
                val durText = RecordingService.formatDuration(item.durationMs / 1000L)
                val sizeMb = item.sizeBytes / (1024.0 * 1024.0)
                val dateText = dateFormat.format(Date(item.dateAddedSec * 1000L))
                b.tvMeta.text = String.format(Locale.US, "%s · %.1f MB · %s", durText, sizeMb, dateText)

                b.ivThumb.setImageBitmap(null)
                b.ivThumb.tag = item.uri
                lifecycleScope.launch(Dispatchers.IO) {
                    val bmp = loadThumbnail(item)
                    withContext(Dispatchers.Main) {
                        if (b.ivThumb.tag == item.uri && bmp != null) {
                            b.ivThumb.setImageBitmap(bmp)
                        }
                    }
                }

                b.root.setOnClickListener { onPlay(item) }
                b.btnShare.setOnClickListener { onShare(item) }
                b.btnDelete.setOnClickListener { onDelete(item) }
            }
        }

        private fun loadThumbnail(item: RecordedVideoItem): Bitmap? {
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    contentResolver.loadThumbnail(item.uri, Size(240, 180), null)
                } else {
                    @Suppress("DEPRECATION")
                    item.dataPath?.let {
                        ThumbnailUtils.createVideoThumbnail(it, MediaStore.Video.Thumbnails.MINI_KIND)
                    }
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
