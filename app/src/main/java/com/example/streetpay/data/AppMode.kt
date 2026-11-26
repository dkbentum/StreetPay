package com.example.streetpay.data

enum class AppMode(
    val title: String,
    val description: String
) {
    STANDARD(
        title = "Standard",
        description = "Default payment POS mode for standard operations"
    ),
    KIOSK(
        title = "Kiosk Mode",
        description = "Standalone self-service terminal mode with locked UI"
    ),
    SERVER(
        title = "Server Mode",
        description = "Serves transaction details on a web dashboard over the local network"
    );

    companion object {
        fun fromName(name: String?): AppMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: STANDARD
    }
}
