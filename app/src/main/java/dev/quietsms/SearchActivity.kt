package dev.quietsms

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView

class SearchActivity : BaseActivity() {
    private val adapter = HitAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private lateinit var empty: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)
        setupChrome(R.id.list)
        actionBar?.setDisplayHomeAsUpEnabled(true)
        title = "Search"

        val list = findViewById<ListView>(R.id.list)
        empty = findViewById(R.id.empty)
        list.emptyView = empty
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            startActivity(Intent(this, ThreadActivity::class.java).putExtra("address", adapter.getItem(pos).address))
        }

        findViewById<EditText>(R.id.query).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = schedule(s?.toString().orEmpty().trim())
        })
    }

    private fun schedule(q: String) {
        pending?.let { handler.removeCallbacks(it) }
        val r = Runnable { search(q) }
        pending = r
        handler.postDelayed(r, 300)
    }

    private fun search(q: String) {
        if (q.length < 2 || checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            empty.text = "Type at least 2 characters"
            adapter.set(emptyList())
            return
        }
        SmsRepo.reader.execute {
            val hits = SmsRepo.search(this, q)
            // Show saved contacts by name, as the inbox does (follows the "contact names" setting).
            hits.forEach { it.name = Contacts.label(this, it.address) }
            runOnUiThread {
                empty.text = "No matches"
                adapter.set(hits)
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) { finish(); return true }
        return super.onOptionsItemSelected(item)
    }

    inner class HitAdapter : BaseAdapter() {
        private var items: List<SearchHit> = emptyList()
        fun set(v: List<SearchHit>) { items = v; notifyDataSetChanged() }
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_conversation, parent, false)
            val h = items[position]
            val label = h.name ?: Sender.display(h.address)
            Avatar.bind(v.findViewById(R.id.avatar), Sender.key(h.address), label)
            v.findViewById<TextView>(R.id.title).text = label
            v.findViewById<TextView>(R.id.snippet).apply { text = h.body; maxLines = 2 } // show more of the match
            v.findViewById<TextView>(R.id.date).text = Fmt.date(this@SearchActivity, h.date)
            return v
        }
    }
}
