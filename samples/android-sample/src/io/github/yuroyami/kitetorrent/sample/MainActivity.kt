package io.github.yuroyami.kitetorrent.sample

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A field for a magnet link, two buttons that say where it goes, and a list of what is going on. */
class MainActivity : Activity() {
    private val downloads by lazy { Downloads.of(this) }
    private val link by lazy { EditText(this).apply { id = R.id.link; hint = "magnet:?xt=…" } }
    private val list by lazy { TextView(this) }
    private var error = ""
    private var watching: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Some systems recolor an app in dark mode, so this and the theme say no.
        if (Build.VERSION.SDK_INT >= 29) window.decorView.isForceDarkAllowed = false
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(link)
            addView(Button(context).apply { text = "Into the app"; setOnClickListener { add(null) } })
            addView(Button(context).apply {
                text = "Into a folder"
                setOnClickListener { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK) }
            })
            addView(list)
        })
        // Without it the router and peers in the same network cannot be reached. The rest works.
        if (Build.VERSION.SDK_INT >= 37) requestPermissions(arrayOf("android.permission.ACCESS_LOCAL_NETWORK"), LOCAL_NETWORK)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val tree = data?.data ?: return
        // the permission would end with the process otherwise
        contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        add(tree)
    }

    private fun add(folder: Uri?) {
        val text = link.text.toString()
        downloads.scope.launch { attempt { downloads.add(text, folder) } }
    }

    private suspend fun attempt(what: suspend () -> Unit) = try {
        what()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        error = "$e\n"
    }

    override fun onStart() {
        super.onStart()
        watching = CoroutineScope(Dispatchers.Main).launch {
            while (true) {
                attempt {
                    list.text = error + downloads.torrents().map { "${it.torrent.name}: ${(it.progress() * 100).toInt()}% ${it.state}" }.joinToString("\n")
                }
                delay(1_000)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        watching?.cancel()
        downloads.scope.launch { attempt { downloads.saveAll() } }
    }

    private companion object {
        const val PICK = 1
        const val LOCAL_NETWORK = 2
    }
}
