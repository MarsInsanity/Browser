package app.strata.browser

import android.graphics.Matrix
import android.os.Bundle
import android.os.LocaleList
import android.view.ViewStructure
import android.view.autofill.AutofillId
import android.view.autofill.AutofillValue

/** A ViewStructure that records the tree autofill services would receive. */
class RecordingStructure : ViewStructure() {
    var recordedClass: String? = null
    var recordedDomain: String? = null
    private val children = mutableListOf<RecordingStructure?>()
    private var id: AutofillId? = null
    private val extras = Bundle()

    fun all(): List<RecordingStructure> = listOf(this) + children.filterNotNull().flatMap { it.all() }

    fun dump(indent: String = ""): String =
        "$indent$recordedClass (${children.size} children, ${children.count { it == null }} unfilled)\n" + children.filterNotNull().joinToString("") { it.dump("$indent  ") }

    override fun addChildCount(num: Int): Int { val start = children.size; repeat(num) { children += null }; return start }
    override fun asyncCommit() {}
    override fun asyncNewChild(index: Int): ViewStructure = newChild(index)
    override fun getAutofillId(): AutofillId? = id
    override fun getChildCount(): Int = children.size
    override fun getExtras(): Bundle = extras
    override fun getHint(): CharSequence? = null
    override fun getText(): CharSequence? = null
    override fun getTextSelectionEnd(): Int = -1
    override fun getTextSelectionStart(): Int = -1
    override fun hasExtras(): Boolean = false
    override fun newChild(index: Int): ViewStructure = RecordingStructure().also { children[index] = it }
    override fun newHtmlInfoBuilder(tagName: String): HtmlInfo.Builder = throw UnsupportedOperationException()
    override fun setAccessibilityFocused(state: Boolean) {}
    override fun setActivated(state: Boolean) {}
    override fun setAlpha(alpha: Float) {}
    override fun setAutofillHints(hint: Array<out String>?) {}
    override fun setAutofillId(id: AutofillId) { this.id = id }
    override fun setAutofillId(parentId: AutofillId, virtualId: Int) {}
    override fun setAutofillOptions(options: Array<out CharSequence>?) {}
    override fun setAutofillType(type: Int) {}
    override fun setAutofillValue(value: AutofillValue?) {}
    override fun setCheckable(state: Boolean) {}
    override fun setChecked(state: Boolean) {}
    override fun setChildCount(num: Int) { children.clear(); repeat(num) { children += null } }
    override fun setClassName(className: String?) { recordedClass = className }
    override fun setClickable(state: Boolean) {}
    override fun setContentDescription(contentDescription: CharSequence?) {}
    override fun setContextClickable(state: Boolean) {}
    override fun setDataIsSensitive(sensitive: Boolean) {}
    override fun setDimens(left: Int, top: Int, scrollX: Int, scrollY: Int, width: Int, height: Int) {}
    override fun setElevation(elevation: Float) {}
    override fun setEnabled(state: Boolean) {}
    override fun setFocusable(state: Boolean) {}
    override fun setFocused(state: Boolean) {}
    override fun setHint(hint: CharSequence?) {}
    override fun setHtmlInfo(htmlInfo: HtmlInfo) {}
    override fun setId(id: Int, packageName: String?, typeName: String?, entryName: String?) {}
    override fun setInputType(inputType: Int) {}
    override fun setLocaleList(localeList: LocaleList?) {}
    override fun setLongClickable(state: Boolean) {}
    override fun setOpaque(opaque: Boolean) {}
    override fun setSelected(state: Boolean) {}
    override fun setText(text: CharSequence?) {}
    override fun setText(text: CharSequence?, selectionStart: Int, selectionEnd: Int) {}
    override fun setTextLines(charOffsets: IntArray?, baselines: IntArray?) {}
    override fun setTextStyle(size: Float, fgColor: Int, bgColor: Int, style: Int) {}
    override fun setTransformation(matrix: Matrix?) {}
    override fun setVisibility(visibility: Int) {}
    override fun setWebDomain(domain: String?) { recordedDomain = domain }
}
