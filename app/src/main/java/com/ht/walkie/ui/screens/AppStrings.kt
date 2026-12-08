package com.ht.walkie

object AppStrings {
    const val DEFAULT_ROOM_ID = "default-room"
    const val DEFAULT_USER_NAME = "Seseorang"
    fun randomDefaultNickname(): String = "User_${(1000..9999).random()}"

    // Status Koneksi
    const val STATUS_INITIALIZING = "Menginisialisasi..."
    const val STATUS_CONNECTING = "Menghubungkan..."
    const val STATUS_CONNECTED = "Terhubung (Standby)"
    const val STATUS_DISCONNECTED = "Terputus"
    const val STATUS_TRANSMITTING = "BERBICARA (Transmitting)..."
    fun statusReceiving(speaker: String): String = "MENDENGARKAN: $speaker"
    fun statusReconnecting(attempt: Int, max: Int): String = "Reconnect ($attempt/$max)..."
    fun statusError(detail: String): String = "Error: $detail"

    // Tombol PTT & UI Labels
    const val PTT_NORMAL = "TEKAN & TAHAN"
    const val PTT_LOCKED = "(Klik untuk Lepas)"
    const val USERS_TITLE = "PARTISIPAN DALAM ROOM:"
    const val USERS_NO_PARTICIPANTS = "Tidak ada pengguna lain"
    const val HINT_ROOM_INPUT = "Masukkan Nama Room"
    const val BUTTON_RETRY = "RETRY"
    const val BUTTON_JOIN = "JOIN"
    const val BUTTON_CANCEL = "Batal"

    // UI Elements
    const val CHANNEL_LABEL = "Channel: "
    const val BUTTON_CHANGE = "Ubah"
    const val PING_LABEL = "Ping: "
    const val CHAT_TITLE = "Chat"
    const val CHAT_PLACEHOLDER = "Tulis..."
    const val CHAT_SEND = "Kirim"
    const val NO_PARTICIPANTS = "Tidak ada peserta"
    const val NO_MESSAGES = "Belum ada pesan"
    const val PHOTO_DESC = "Profile photo"

    // Overlay Sign-In
    const val OVERLAY_TITLE = "Masuk ke Walkie"
    const val SIGN_IN_BUTTON_LABEL = "Masuk dengan Google"
    const val SIGN_IN_BUTTON_LOADING = "Menghubungkan akun..."
    const val ANONYMOUS_SIGN_IN_BUTTON_LABEL = "Masuk sebagai Tamu (Anonim)"

    // Overlay Ubah Nama
    const val OVERLAY_NICKNAME_TITLE = "Ubah Nama Panggilan"
    const val OVERLAY_NICKNAME_HINT = "Masukkan nama baru"
    const val OVERLAY_NICKNAME_BUTTON = "Simpan"

    // Error Messages
    const val ERROR_EMPTY_NICKNAME = "Nama panggilan tidak boleh kosong!"
    const val ERROR_MIC_PERMISSION = "Izin mikrofon diperlukan untuk menggunakan Walkie-Talkie!"
    const val ERROR_NO_INTERNET = "Koneksi Internet Terputus"
    const val ERROR_MIC_DENIED = "Izin Mikrofon Ditolak"
    const val ERROR_FETCH_TOKEN = "Gagal mengambil token"
    const val ERROR_TOKEN_REFRESH_FAILED = "Gagal memperbarui token, silakan coba lagi nanti"
    const val ERROR_TOKEN_EXPIRED = "Token autentikasi kedaluwarsa, silakan coba lagi"
    const val ERROR_ROOM_NOT_FOUND = "Room tidak ditemukan"
    const val ERROR_PEER_NAME_MISSING = "Identitas peer belum siap, coba lagi"
    const val ERROR_CREATE_ROOM = "Gagal membuat/menemukan SFU room"
    const val ERROR_JOIN_ROOM = "Gagal join ke room"
    const val ERROR_GENERAL = "Terjadi kesalahan"
    const val ERROR_DISCONNECTED_PERMANENT = "Koneksi terputus permanen."
    const val ERROR_MIC_NOT_GRANTED = "Izin mikrofon belum diberikan"
    const val ERROR_AUDIO_FOCUS_DENIED = "Akses audio sedang digunakan aplikasi lain"
    const val ERROR_AUDIO_CAPTURE_FAILED = "Gagal membaca audio dari mikrofon"
    const val ERROR_SIGN_IN_FAILED = "Sign in gagal"
    const val ERROR_UPLOAD_PHOTO_FAILED = "Gagal mengunggah foto profil"
    const val ERROR_CREDENTIAL_TYPE_UNKNOWN = "Tipe credential tidak dikenali"
    const val ERROR_FIREBASE_USER_NULL = "user null setelah sign-in"

    // Utility
    fun userListItem(user: String): String = "> $user"
}
