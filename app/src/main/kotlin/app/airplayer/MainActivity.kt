package app.airplayer

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

/** The file browser: storage, folders and video files, driven by the remote's D-pad. */
class MainActivity : Activity() {
    private enum class Kind { RECENT, STORAGE, DIR, FILE, GRANT, HEADER, HISTORY, CLEAR }

    private class Entry(
        val kind: Kind, val name: String, val sub: String = "",
        val file: File? = null, val uri: String? = null, val progress: Int = -1,
    )

    private lateinit var list: ListView
    private lateinit var pathView: TextView
    private lateinit var empty: TextView
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var dir: File? = null
    private var history = false
    private var entries: List<Entry> = emptyList()
    private val lastChild = HashMap<String, String>()
    private var loadId = 0

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.main)
        list = findViewById(R.id.list)
        pathView = findViewById(R.id.path)
        empty = findViewById(R.id.empty)
        list.adapter = adapter
        list.itemsCanFocus = false
        list.setOnItemClickListener { _, _, i, _ -> open(entries[i]) }
        list.setOnItemLongClickListener { _, _, i, _ ->
            val e = entries[i]
            if (e.kind == Kind.RECENT && e.uri != null) { confirmForget(e); true } else false
        }
        if (Build.VERSION.SDK_INT < 30 &&
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1)
        val saved = b?.getString("dir") ?: Store.prefs(this).getString("dir", null)
        dir = saved?.let { File(it) }?.takeIf { it.isDirectory && it.canRead() }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        dir?.let { out.putString("dir", it.path) }
    }

    override fun onResume() {
        super.onResume()
        load(dir, selectedName())
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) = load(dir, null)

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    private fun selectedName(): String? = entries.getOrNull(list.selectedItemPosition)?.let { it.file?.name ?: it.uri }

    private fun hasAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun open(e: Entry) {
        when (e.kind) {
            Kind.GRANT -> grant()
            Kind.STORAGE, Kind.DIR -> load(e.file, null)
            Kind.RECENT -> play(Uri.parse(e.uri), null)
            Kind.FILE -> {
                // Hand the whole folder over so the next file plays when this one ends.
                val files = entries.filter { it.kind == Kind.FILE }.mapNotNull { it.file }
                play(Uri.fromFile(e.file), ArrayList(files.map { Uri.fromFile(it).toString() }))
            }
            Kind.HISTORY -> { history = true; load(null, null) }
            Kind.CLEAR -> dialog().setMessage("Clear the whole playback history? Resume positions are removed too.")
                .setPositiveButton("Clear") { _, _ -> Store.clear(this); load(null, null) }
                .setNegativeButton("Cancel", null).show()
            Kind.HEADER -> {}
        }
    }

    private fun dialog() = android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun confirmForget(e: Entry) {
        dialog().setMessage("Remove \"${e.name}\" from the history?")
            .setPositiveButton("Remove") { _, _ -> Store.forget(this, e.uri!!); load(null, null) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun play(uri: Uri, playlist: ArrayList<String>?) {
        val i = Intent(this, PlayerActivity::class.java).setData(uri)
        if (playlist != null && playlist.size in 2..500) i.putStringArrayListExtra("playlist", playlist)
        startActivity(i)
    }

    private fun grant() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {}
            }
        } else requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE), 1)
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_BACK && dir != null) { up(); return true }
        if (code == KeyEvent.KEYCODE_BACK && history) { history = false; load(null, "history"); return true }
        // Menu on a history row offers to remove it (same as a long press on OK).
        if (code == KeyEvent.KEYCODE_MENU) {
            val e = entries.getOrNull(list.selectedItemPosition)
            if (e != null && e.kind == Kind.RECENT) { confirmForget(e); return true }
        }
        return super.onKeyDown(code, e)
    }

    private fun up() {
        val d = dir ?: return
        val parent = d.parentFile
        val isRoot = roots().any { it.first.path == d.path }
        if (isRoot || parent == null || !parent.canRead()) load(null, d.path) else load(parent, d.name)
    }

    /** Readable storage roots: internal storage first, then USB drives and SD cards. */
    private fun roots(): List<Pair<File, String>> {
        val out = ArrayList<Pair<File, String>>()
        val seen = HashSet<String>()
        val primary = Environment.getExternalStorageDirectory()
        if (primary.canRead()) { out.add(primary to "Internal storage"); seen.add(primary.canonicalPath) }
        for (f in getExternalFilesDirs(null)) {
            val p = f?.path ?: continue
            val i = p.indexOf("/Android/")
            if (i <= 0) continue
            val root = File(p.substring(0, i))
            if (root.canRead() && seen.add(root.canonicalPath)) out.add(root to "USB / SD  ${root.name}")
        }
        for (base in arrayOf("/storage", "/mnt/media_rw")) {
            File(base).listFiles()?.forEach { f ->
                if (f.isDirectory && f.name != "emulated" && f.name != "self" && f.canRead() &&
                    (f.list()?.isNotEmpty() == true) && seen.add(f.canonicalPath)
                ) out.add(f to "USB / SD  ${f.name}")
            }
        }
        return out
    }

    private fun load(target: File?, focusName: String?) {
        val id = ++loadId
        val d = target?.takeIf { it.isDirectory && it.canRead() }
        if (d != null) history = false
        val hist = history
        io.execute {
            val items = try { if (d != null) listing(d) else if (hist) historyList() else home() } catch (_: Exception) { emptyList() }
            ui.post {
                if (id != loadId || isFinishing) return@post
                dir = d
                Store.prefs(this).edit().putString("dir", d?.path).apply()
                entries = items
                adapter.notifyDataSetChanged()
                pathView.text = d?.path ?: if (hist) "Playback history" else ""
                empty.text = if (d != null) "No videos in this folder" else if (hist) "Nothing played yet" else "No storage found"
                empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                val want = focusName ?: d?.let { lastChild[it.path] }
                var idx = items.indexOfFirst { want != null && (it.file?.name == want || it.file?.path == want || it.uri == want) }
                if (idx < 0) idx = items.indexOfFirst { it.kind != Kind.HEADER }
                if (idx >= 0) list.setSelection(idx)
                list.requestFocus()
            }
        }
    }

    private fun home(): List<Entry> {
        val out = ArrayList<Entry>()
        if (!hasAccess()) out.add(Entry(Kind.GRANT, "Allow access to files", "needed to list your videos"))
        val all = available()
        val rec = all.filter { it.unfinished }.take(5)
        if (rec.isNotEmpty()) {
            out.add(Entry(Kind.HEADER, "Continue watching"))
            for (r in rec) out.add(recentEntry(r, false))
        }
        if (all.isNotEmpty()) out.add(Entry(Kind.HISTORY, "Playback history", "${all.size} played", uri = "history"))
        out.add(Entry(Kind.HEADER, "Storage"))
        val roots = roots()
        for ((f, label) in roots) out.add(Entry(Kind.STORAGE, label, "${fmtSize(f.freeSpace)} free of ${fmtSize(f.totalSpace)}", f))
        roots.firstOrNull()?.first?.let { p ->
            for (n in arrayOf("Download", "Movies", "Download/AirFiber")) {
                val f = File(p, n)
                if (f.isDirectory && f.canRead()) out.add(Entry(Kind.DIR, n, "", f))
            }
        }
        return out
    }

    /** Played files that can still be opened (a file on an unplugged drive is skipped, not forgotten). */
    private fun available(): List<Store.Recent> = Store.recents(this).filter { r ->
        val u = Uri.parse(r.uri)
        u.scheme != "file" || File(u.path ?: "").exists()
    }

    private fun recentEntry(r: Store.Recent, withDate: Boolean): Entry {
        val where = when {
            r.pos == 0L && r.dur > 0 -> "watched · ${fmtTime(r.dur)}"
            r.dur > 0 -> "${fmtTime(r.pos)} / ${fmtTime(r.dur)}"
            else -> fmtTime(r.pos)
        }
        val date = if (withDate && r.at > 0) DATE.format(java.util.Date(r.at)) + "   ·   " else ""
        return Entry(
            Kind.RECENT, r.title, date + where, uri = r.uri,
            progress = if (r.dur > 0 && r.unfinished) (r.pos * 1000 / r.dur).toInt() else -1,
        )
    }

    private fun historyList(): List<Entry> {
        val all = available()
        if (all.isEmpty()) return emptyList()
        val out = ArrayList<Entry>(all.size + 2)
        out.add(Entry(Kind.HEADER, "Newest first  ·  hold OK or press Menu on a row to remove it"))
        for (r in all) out.add(recentEntry(r, true))
        out.add(Entry(Kind.CLEAR, "Clear history", ""))
        return out
    }

    private fun listing(d: File): List<Entry> {
        val all = d.listFiles() ?: return emptyList()
        val dirs = ArrayList<File>()
        val files = ArrayList<File>()
        for (f in all) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) dirs.add(f) else if (isMedia(f.name)) files.add(f)
        }
        dirs.sortWith(NATURAL)
        files.sortWith(NATURAL)
        val pos = HashMap<String, Store.Recent>()
        for (r in Store.recents(this)) pos[r.uri] = r
        val out = ArrayList<Entry>(dirs.size + files.size)
        for (f in dirs) out.add(Entry(Kind.DIR, f.name, "", f))
        for (f in files) {
            val r = pos[Uri.fromFile(f).toString()]
            out.add(
                Entry(
                    Kind.FILE, f.name, fmtSize(f.length()), f,
                    progress = if (r != null && r.dur > 0) (r.pos * 1000 / r.dur).toInt() else -1,
                )
            )
        }
        return out
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(i: Int) = entries[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(i: Int) = entries[i].kind != Kind.HEADER
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val v = old ?: layoutInflater.inflate(R.layout.row, parent, false)
            val e = entries[i]
            val icon = v.findViewById<TextView>(R.id.icon)
            val name = v.findViewById<TextView>(R.id.name)
            val sub = v.findViewById<TextView>(R.id.sub)
            val bar = v.findViewById<ProgressBar>(R.id.progress)
            val header = e.kind == Kind.HEADER
            icon.text = when (e.kind) {
                Kind.RECENT, Kind.FILE -> "▶"
                Kind.STORAGE -> "⛃"
                Kind.DIR -> "▤"
                Kind.GRANT -> "!"
                Kind.HISTORY -> "↺"
                Kind.CLEAR -> "✕"
                Kind.HEADER -> ""
            }
            icon.visibility = if (header) View.GONE else View.VISIBLE
            name.text = e.name
            name.textSize = if (header) 14f else 17f
            name.setTextColor(if (header) 0xFF9AA7B4.toInt() else 0xFFF2F5F8.toInt())
            sub.text = e.sub
            bar.visibility = if (e.progress >= 0) View.VISIBLE else View.GONE
            if (e.progress >= 0) bar.progress = e.progress
            return v
        }
    }

    override fun onPause() {
        super.onPause()
        val d = dir ?: return
        entries.getOrNull(list.selectedItemPosition)?.file?.let { lastChild[d.path] = it.name }
    }

    companion object {
        private val DATE = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US)
        private val EXT = setOf(
            "mkv", "mp4", "m4v", "mov", "avi", "ts", "m2ts", "mts", "webm", "flv", "wmv", "mpg", "mpeg", "vob", "3gp",
            "ogv", "divx", "f4v", "mp3", "m4a", "flac", "aac", "ogg", "opus", "wav", "ac3", "mka",
        )

        fun isMedia(name: String): Boolean {
            val i = name.lastIndexOf('.')
            return i > 0 && name.substring(i + 1).lowercase() in EXT
        }

        /** Orders "Episode 2" before "Episode 10". */
        val NATURAL = Comparator<File> { a, b -> natural(a.name.lowercase(), b.name.lowercase()) }

        private fun natural(a: String, b: String): Int {
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                val ca = a[i]
                val cb = b[j]
                if (ca.isDigit() && cb.isDigit()) {
                    var ei = i
                    while (ei < a.length && a[ei].isDigit()) ei++
                    var ej = j
                    while (ej < b.length && b[ej].isDigit()) ej++
                    val na = a.substring(i, ei).trimStart('0')
                    val nb = b.substring(j, ej).trimStart('0')
                    if (na.length != nb.length) return na.length - nb.length
                    val c = na.compareTo(nb)
                    if (c != 0) return c
                    i = ei; j = ej
                } else {
                    if (ca != cb) return ca.compareTo(cb)
                    i++; j++
                }
            }
            return (a.length - i) - (b.length - j)
        }
    }
}
