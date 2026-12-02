package com.freedm.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

enum class Status { QUEUED, DOWNLOADING, RETRYING, DONE, FAILED, CANCELLED }

data class DlItem(
    val id: Int,
    val url: String,
    val name: String,
    val downloaded: Long = 0,
    val total: Long = -1,
    val speed: Long = 0,
    val status: Status = Status.QUEUED,
    val message: String = ""
) {
    val active get() = status == Status.QUEUED || status == Status.DOWNLOADING || status == Status.RETRYING
}

/** In-memory state shared between the service and the UI. */
object DownloadStore {
    val items = MutableStateFlow<List<DlItem>>(emptyList())

    fun get(id: Int) = items.value.firstOrNull { it.id == id }

    fun add(item: DlItem) = items.update { it + item }

    fun update(id: Int, f: (DlItem) -> DlItem) =
        items.update { list -> list.map { if (it.id == id) f(it) else it } }

    fun remove(id: Int) = items.update { list -> list.filter { it.id != id } }
}
