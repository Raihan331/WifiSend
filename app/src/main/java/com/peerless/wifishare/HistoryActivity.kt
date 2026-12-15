package com.peerless.wifishare

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject

data class HistoryRecord(
    val id: String,
    val directionAndStatus: String,
    val fileName: String,
    val timestamp: String
)

class HistoryActivity : AppCompatActivity() {

    private lateinit var rvHistoryList: RecyclerView
    private lateinit var tvEmptyHistory: TextView
    private lateinit var adapter: HistoryAdapter
    private val records = mutableListOf<HistoryRecord>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)

        rvHistoryList = findViewById(R.id.rvHistoryList)
        tvEmptyHistory = findViewById(R.id.tvEmptyHistory)

        adapter = HistoryAdapter(records) { position ->
            deleteSingleRecord(position)
        }
        rvHistoryList.layoutManager = LinearLayoutManager(this)
        rvHistoryList.adapter = adapter

        findViewById<Button>(R.id.btnClearAllHistory).setOnClickListener {
            val prefs = getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
            prefs.edit().remove("history_json").remove("history").apply()
            records.clear()
            adapter.notifyDataSetChanged()
            updateEmptyState()
            Toast.makeText(this, "All History Cleared", Toast.LENGTH_SHORT).show()
        }

        loadRecords()
    }

    private fun loadRecords() {
        records.clear()
        val prefs = getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
        val jsonStr = prefs.getString("history_json", "[]") ?: "[]"
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                records.add(
                    HistoryRecord(
                        id = obj.optString("id"),
                        directionAndStatus = obj.optString("status"),
                        fileName = obj.optString("name"),
                        timestamp = obj.optString("time")
                    )
                )
            }
        } catch (_: Exception) {}
        adapter.notifyDataSetChanged()
        updateEmptyState()
    }

    private fun deleteSingleRecord(position: Int) {
        if (position !in records.indices) return
        records.removeAt(position)
        saveRecords()
        adapter.notifyItemRemoved(position)
        adapter.notifyItemRangeChanged(position, records.size)
        updateEmptyState()
        Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
    }

    private fun saveRecords() {
        val arr = JSONArray()
        for (rec in records) {
            val obj = JSONObject().apply {
                put("id", rec.id)
                put("status", rec.directionAndStatus)
                put("name", rec.fileName)
                put("time", rec.timestamp)
            }
            arr.put(obj)
        }
        val prefs = getSharedPreferences("wifi_share_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("history_json", arr.toString()).apply()
    }

    private fun updateEmptyState() {
        tvEmptyHistory.visibility = if (records.isEmpty()) View.VISIBLE else View.GONE
    }

    class HistoryAdapter(
        private val items: List<HistoryRecord>,
        private val onDeleteClick: (Int) -> Unit
    ) : RecyclerView.Adapter<HistoryAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvStatus: TextView = v.findViewById(R.id.tvHistoryStatus)
            val btnDelete: Button = v.findViewById(R.id.btnDeleteHistoryItem)
            val tvName: TextView = v.findViewById(R.id.tvHistoryFileName)
            val tvTime: TextView = v.findViewById(R.id.tvHistoryTime)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_history, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvStatus.text = item.directionAndStatus
            holder.tvName.text = item.fileName
            holder.tvTime.text = item.timestamp
            holder.btnDelete.setOnClickListener {
                onDeleteClick(holder.adapterPosition)
            }
        }

        override fun getItemCount(): Int = items.size
    }
}
