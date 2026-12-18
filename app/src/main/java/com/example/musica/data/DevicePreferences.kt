package com.example.musica.data

import android.content.Context
import android.app.backup.BackupManager
import org.json.JSONArray
import org.json.JSONObject

data class DlnaDevice(
    val id: String,
    val name: String,
    val location: String,
    val transportType: String,
    val transportUrl: String,
    val renderingType: String?,
    val renderingUrl: String?,
    val included: Boolean = false,
    val found: Boolean = true
)

data class DeviceSettings(val devices: List<DlnaDevice> = emptyList(), val selectedId: String? = null)

class DevicePreferences(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = context.applicationContext.getSharedPreferences("dlna_devices", Context.MODE_PRIVATE)

    fun load(): DeviceSettings {
        val array = JSONArray(preferences.getString("devices", "[]"))
        val devices = (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            DlnaDevice(
                item.getString("id"), item.getString("name"), item.getString("location"),
                item.getString("transportType"), item.getString("transportUrl"),
                item.optString("renderingType").ifBlank { null },
                item.optString("renderingUrl").ifBlank { null },
                item.optBoolean("included"), item.optBoolean("found", true)
            )
        }
        return DeviceSettings(devices, preferences.getString("selected", null)?.takeIf { id ->
            devices.any { it.id == id && it.included }
        })
    }

    fun save(settings: DeviceSettings): Boolean {
        val array = JSONArray()
        settings.devices.forEach { device ->
            array.put(JSONObject().apply {
                put("id", device.id)
                put("name", device.name)
                put("location", device.location)
                put("transportType", device.transportType)
                put("transportUrl", device.transportUrl)
                put("renderingType", device.renderingType)
                put("renderingUrl", device.renderingUrl)
                put("included", device.included)
                put("found", device.found)
            })
        }
        val saved = preferences.edit().putString("devices", array.toString())
            .putString("selected", settings.selectedId).commit()
        if (saved) BackupManager.dataChanged(appContext.packageName)
        return saved
    }
}
