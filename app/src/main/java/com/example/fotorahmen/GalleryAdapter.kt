package com.example.fotorahmen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/** Horizontale Minigalerie mit Vorschaubildern aller Elemente der Diashow. */
class GalleryAdapter(
    private val context: Context,
    private val onClick: (Int) -> Unit,
) : RecyclerView.Adapter<GalleryAdapter.Holder>() {

    var items: List<FrameItem> = emptyList()
        private set
    var currentIndex = -1
        private set

    private val density = context.resources.displayMetrics.density
    val itemSizePx = (THUMB_DP * density).toInt()
    private val marginPx = (4 * density).toInt()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val loader = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<Uri, Bitmap>(cacheSizeKb()) {
        override fun sizeOf(key: Uri, value: Bitmap) = value.byteCount / 1024
    }

    class Holder(val frame: FrameLayout, val image: ImageView, val badge: TextView) :
        RecyclerView.ViewHolder(frame) {
        @Volatile var boundUri: Uri? = null
    }

    fun setItems(newItems: List<FrameItem>, current: Int) {
        items = newItems
        currentIndex = current
        notifyDataSetChanged()
    }

    fun setCurrent(index: Int) {
        val old = currentIndex
        currentIndex = index
        if (old in items.indices) notifyItemChanged(old)
        if (index in items.indices) notifyItemChanged(index)
    }

    override fun getItemCount() = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val frame = FrameLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(itemSizePx, itemSizePx).apply {
                setMargins(marginPx, 0, marginPx, 0)
            }
            setPadding(marginPx, marginPx, marginPx, marginPx)
        }
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
        }
        val badge = TextView(context).apply {
            text = "▶"
            textSize = 18f
            setTextColor(Color.WHITE)
            setShadowLayer(6f, 0f, 0f, Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER)
        }
        frame.addView(image)
        frame.addView(badge)
        val holder = Holder(frame, image, badge)
        frame.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onClick(pos)
        }
        return holder
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.boundUri = item.uri
        holder.badge.visibility = if (item.isVideo) android.view.View.VISIBLE else android.view.View.GONE
        // Rahmen um das aktuell gezeigte Bild
        holder.frame.setBackgroundColor(if (position == currentIndex) Color.WHITE else Color.TRANSPARENT)

        val cached = cache.get(item.uri)
        if (cached != null) {
            holder.image.setImageBitmap(cached)
            return
        }
        holder.image.setImageDrawable(null)
        holder.image.setBackgroundColor(PLACEHOLDER)
        loader.execute {
            if (holder.boundUri != item.uri) return@execute // inzwischen weggescrollt
            val bmp = ImageLoading.thumbnail(context, item, itemSizePx) ?: return@execute
            mainHandler.post {
                cache.put(item.uri, bmp)
                if (holder.boundUri == item.uri) holder.image.setImageBitmap(bmp)
            }
        }
    }

    fun shutdown() {
        loader.shutdownNow()
        cache.evictAll()
    }

    private fun cacheSizeKb(): Int = (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt()

    companion object {
        private const val THUMB_DP = 96
        private const val PLACEHOLDER = 0xFF333333.toInt()
        private const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
        private const val WRAP = FrameLayout.LayoutParams.WRAP_CONTENT
    }
}
