package ru.parus32.arenaassistant

import android.app.Activity
import androidx.activity.ComponentActivity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {
    private val heroClasses = listOf(
        "Выбери класс (общие оценки)" to "any",
        "Рыцарь смерти" to "death-knight",
        "Охотник на демонов" to "demon-hunter",
        "Друид" to "druid",
        "Охотник" to "hunter",
        "Маг" to "mage",
        "Паладин" to "paladin",
        "Жрец" to "priest",
        "Разбойник" to "rogue",
        "Шаман" to "shaman",
        "Чернокнижник" to "warlock",
        "Воин" to "warrior"
    )

    private val capturePermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val service = Intent(this, OverlayService::class.java).apply {
                putExtra(OverlayService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayService.EXTRA_RESULT_DATA, result.data)
            }
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(service)
            else startService(service)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 24, 28, 20)
        }
        layout.addView(TextView(this).apply {
            text = "Arena Assistant RU\n\nВыберите класс Арены. Сначала разрешите показ поверх игр, вернитесь сюда и нажмите «Запустить распознавание». Подтвердите запись экрана, затем откройте Hearthstone. После выбора карты нажмите кнопку с названием выбранной карты в окне помощника — он учтёт кривую и племена. «Новая колода» начинает новый набор."
            textSize = 16f
        })
        layout.addView(TextView(this).apply {
            text = "Класс вашей Арены"
            textSize = 14f
            setPadding(0, 12, 0, 4)
        })
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, heroClasses.map { it.first }
        )
        val preferences = getSharedPreferences("arena_assistant", MODE_PRIVATE)
        val selectedKey = preferences.getString("hero_class", "any")
        spinner.setSelection(heroClasses.indexOfFirst { it.second == selectedKey }.coerceAtLeast(0))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                preferences.edit().putString("hero_class", heroClasses[position].second).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        layout.addView(spinner)
        layout.addView(Button(this).apply {
            text = "Разрешить отображение поверх игр"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")))
                }
            }
        })
        layout.addView(Button(this).apply {
            text = "Запустить распознавание"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")))
                } else {
                    val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    capturePermission.launch(manager.createScreenCaptureIntent())
                }
            }
        })
        setContentView(layout)
    }
}
