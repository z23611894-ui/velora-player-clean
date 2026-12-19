package com.velora.player.audio

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AudioDao {
    @Query("SELECT * FROM audio_tracks WHERE isTrashed = 0 ORDER BY dateAddedSec DESC")
    fun observeActive(): Flow<List<AudioTrack>>

    @Query("SELECT * FROM audio_tracks WHERE isTrashed = 1 ORDER BY dateAddedSec DESC")
    fun observeTrash(): Flow<List<AudioTrack>>

    @Query("SELECT * FROM audio_tracks")
    suspend fun allOnce(): List<AudioTrack>

    @Query("SELECT * FROM audio_tracks WHERE uri = :uri LIMIT 1")
    suspend fun byUri(uri: String): AudioTrack?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<AudioTrack>)

    @Query("UPDATE audio_tracks SET lastPositionMs = :positionMs WHERE uri = :uri")
    suspend fun updatePosition(uri: String, positionMs: Long)

    @Query("UPDATE audio_tracks SET isFavorite = :favorite WHERE uri = :uri")
    suspend fun updateFavorite(uri: String, favorite: Boolean)

    @Query("UPDATE audio_tracks SET title = :title WHERE uri = :uri")
    suspend fun updateTitle(uri: String, title: String)

    @Query("UPDATE audio_tracks SET isTrashed = 1, trashReason = :reason WHERE uri = :uri")
    suspend fun moveToTrash(uri: String, reason: String)

    @Query("UPDATE audio_tracks SET isTrashed = 0, trashReason = '' WHERE uri = :uri")
    suspend fun restore(uri: String)

    @Query("DELETE FROM audio_tracks WHERE uri = :uri")
    suspend fun deleteRecord(uri: String)

    @Query("UPDATE audio_tracks SET metadataDateMs = :dateMs, metadataChecked = 1 WHERE uri = :uri")
    suspend fun updateMetadataDate(uri: String, dateMs: Long?)
}
