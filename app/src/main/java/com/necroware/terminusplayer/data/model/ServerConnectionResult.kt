package com.necroware.terminusplayer.data.model

sealed interface ServerConnectionResult {
    data class Success(
        val latencyMs: Long,
        val version: String
    ) : ServerConnectionResult

    data class Error(
        val message: String
    ) : ServerConnectionResult
}
