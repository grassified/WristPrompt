package io.github.grassified.wristprompt.images

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.grassified.wristprompt.openai.InferenceViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ImagePickerEdit(val original: List<String>, val pending: List<String>, val draft: String, val token: Long,
    val pinned: Map<String, LibraryImage>? = null) {
    override fun toString() = "ImagePickerEdit([redacted])"
}
class WatchImagesViewModel(val store: ImageFileStore, private val sync: suspend () -> Boolean) : ViewModel() {
    private val mutable = MutableStateFlow<ImagePickerEdit?>(null)
    val edit = mutable.asStateFlow()
    private val failure = MutableStateFlow<String?>(null)
    val error = failure.asStateFlow()
    fun begin(proof: InferenceViewModel): Boolean {
        if (!proof.canPickPhotos()) return false
        val token = proof.inputToken() ?: return false
        val original = proof.imageSelection.selected.value.toList()
        val pinned = proof.nativeTarget.value?.let { proof.nativePhotos.value?.records.orEmpty().associateBy { it.id } }
        mutable.value = ImagePickerEdit(original, original, proof.chat.value.draft, token, pinned)
        failure.value = null
        refresh()
        return true
    }
    fun toggle(id: String, rendered: ImagePickerEdit? = mutable.value, photo: LibraryImage? = null) {
        val old = mutable.value ?: return
        if (old !== rendered) return
        val image = store.images.value.singleOrNull { it.id == id } ?: return
        if (photo != null && photo != image) return
        val next = if (id in old.pending) old.pending - id else old.pending + id
        if (next.size > ImageLimits.MAX_BATCH) { failure.value = "Select up to 6 photos."; return }
        mutable.value = ImagePickerEdit(old.original, next, old.draft, old.token,
            old.pinned?.let { if (id in next) it + (id to image) else it - id })
    }
    fun clearSelection(rendered: ImagePickerEdit? = mutable.value) {
        if (rendered == null || mutable.value !== rendered) return
        mutable.value = ImagePickerEdit(rendered.original, emptyList(), rendered.draft, rendered.token,
            rendered.pinned?.let { emptyMap() })
    }
    fun cancel() { mutable.value = null; failure.value = null }
    fun apply(proof: InferenceViewModel, rendered: ImagePickerEdit? = mutable.value, applied: () -> Unit) {
        val old = mutable.value ?: return
        if (old !== rendered) return
        viewModelScope.launch {
            try {
                store.load()
                val records = old.pending.map { id ->
                    old.pinned?.getValue(id) ?: store.images.value.single { it.id == id }
                }
                // Resolve each selected file before accepting IDs into the composer.
                old.pending.forEach { store.content(it) }
                if (mutable.value !== old || proof.inputToken() != old.token || proof.chat.value.draft != old.draft ||
                    !proof.applyPhotos(store, old.original, records)) {
                    failure.value = "Draft or library changed. Cancel and select again."; return@launch
                }
                cancel(); applied()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failure.value = "A photo is unavailable. Cancel and select again." }
        }
    }
    fun refresh() { viewModelScope.launch {
        try { store.load(); if (!sync()) failure.value = "Phone sync unavailable. Saved photos remain available offline." }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failure.value = "Photo library unavailable. Existing data was preserved." }
    } }
}
