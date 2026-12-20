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
    private enum class Kind { RECENT, STORAGE, DIR, FILE, GRANT, HEADER }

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
            if (e.kind == Kind.RECENT && e.uri != null) { Store.forget(this, e.uri); load(null, null); true } else false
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
            Kind.HEADER -> {}
        }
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
        io.execute {
            val items = try { if (d == null) home() else listing(d) } catch (_: Exception) { emptyList() }
            ui.post {
                if (id != loadId || isFinishing) return@post
                dir = d
                Store.prefs(this).edit().putString("dir", d?.path).apply()
                entries = items
                adapter.notifyDataSetChanged()
                pathView.text = d?.path ?: ""
                empty.text = if (d == null) "No storage found" else "No videos in this folder"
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
        val rec = Store.recents(this).filter { r ->
            val u = Uri.parse(r.uri)
            u.scheme != "file" || File(u.path ?: "").exists()
        }.take(6)
        if (rec.isNotEmpty()) {
            out.add(Entry(Kind.HEADER, "Continue watching"))
            for (r in rec) out.add(
                Entry(
                    Kind.RECENT, r.title,
                    if (r.dur > 0) "${fmtTime(r.pos)} / ${fmtTime(r.dur)}" else fmtTime(r.pos),
                    uri = r.uri, progress = if (r.dur > 0) (r.pos * 1000 / r.dur).toInt() else -1,
                )
            )
        }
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
