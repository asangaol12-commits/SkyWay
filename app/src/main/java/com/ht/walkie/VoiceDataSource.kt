package com.ht.walkie

interface VoiceDataSource {
    val isSkyWayInitialized: Boolean
    fun initSkyWay(userId: String, roomId: String, onComplete: Runnable)
    fun joinRoom(roomId: String, nickname: String, photoUrl: String)
    fun notifyNetworkAvailable()
    fun setPttSpeaking(speaking: Boolean)
    suspend fun cleanup() 
}