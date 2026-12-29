package net.ryuya_dev.ctslivetranslate.ui

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException
import net.ryuya_dev.ctslivetranslate.R

private const val ARG_ENTRY = "entry"

private fun LicenseEntry.displayName(context: Context): String {
    val name = context.getString(title)
    return version?.let { context.getString(R.string.license_component_version, name, it) } ?: name
}

class LicenseListDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val builder = MaterialAlertDialogBuilder(requireContext())
        val inflater = LayoutInflater.from(builder.context)
        val list = LinearLayout(builder.context).apply { orientation = LinearLayout.VERTICAL }
        for (entry in LicenseEntry.entries) {
            val row = inflater.inflate(R.layout.item_license, list, false)
            row.findViewById<TextView>(R.id.license_component).text = entry.displayName(builder.context)
            row.findViewById<TextView>(R.id.license_label).setText(entry.license.label)
            row.setOnClickListener {
                // 本文を閉じたときに一覧のスクロール位置を保つ。
                LicenseTextDialog().apply {
                    arguments = bundleOf(ARG_ENTRY to entry.name)
                }.show(childFragmentManager, "license_text")
            }
            list.addView(row)
        }
        return builder
            .setTitle(R.string.open_source_licenses)
            .setView(ScrollView(builder.context).apply { addView(list) })
            .setPositiveButton(R.string.license_close, null)
            .create()
    }
}

class LicenseTextDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val entry = LicenseEntry.valueOf(requireNotNull(requireArguments().getString(ARG_ENTRY)))
        val context = requireContext()
        val body = try {
            context.assets.open(entry.license.assetPath).bufferedReader().use { it.readText() }
        } catch (_: IOException) {
            getString(R.string.license_read_error)
        }
        val message = buildString {
            appendLine(getString(entry.license.label))
            for (module in entry.modules) appendLine(module)
            appendLine()
            append(body)
        }
        return MaterialAlertDialogBuilder(context)
            .setTitle(entry.displayName(context))
            .setMessage(message)
            .setPositiveButton(R.string.license_close, null)
            .create()
    }

    override fun onStart() {
        super.onStart()
        dialog?.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }
}
