package com.example.streetpay.learnwarn

/** Built-in lessons. They work offline. Lesson 1 is always "How to use TransPay". */
object Lessons {
    data class Part(val title: String, val body: String)
    data class Lesson(val id: String, val title: String, val summary: String, val parts: List<Part>)

    val howToUse = Lesson(
        id = "how_to_use",
        title = "How to use TransPay",
        summary = "Confirming payments, cards, voice, actions, limits and modes",
        parts = listOf(
            Part(
                "Confirming a payment",
                "When someone pays you by mobile money, TransPay reads the payment SMS and shows it as a card " +
                    "on the Transactions screen: the sender's name, the amount, the reference, the transaction ID " +
                    "and the time. Check the amount and name on the card before you hand over goods."
            ),
            Part(
                "The Suspicious label",
                "Real payment messages come from the network's official sender, such as MobileMoney or T-CASH. " +
                    "If a message looks like a payment but came from an ordinary phone number, TransPay shows it in red " +
                    "with the label Suspicious. Do not treat it as money received. It is not counted in your totals."
            ),
            Part(
                "Marking payments as seen",
                "Swipe a card sideways 2 times, quickly, to mark it as seen. It turns grey. " +
                    "To make a grey card green (unseen) again, swipe it 4 times. A small hint counts your swipes. " +
                    "Press and hold a card to open its menu: mark as seen, mark as unseen, or read aloud."
            ),
            Part(
                "Hearing a payment",
                "Tap a card three times quickly to hear it read aloud. You can also turn on automatic announcements " +
                    "in Settings, under Voice announcements, so each new payment is read out as it arrives."
            ),
            Part(
                "Actions: Send Cash and Cash Out",
                "Open the Actions tab to send cash or cash out. Choose a saved recipient or agent, or type new details, " +
                    "then enter the amount. Before anything happens you must approve it on the confirmation screen. " +
                    "Always check the name and number there. If you are not sure, press Reject."
            ),
            Part(
                "Limits and trustees",
                "In Settings, under Limits and trustees, you can set the highest amount for one action. " +
                    "If an action is above it, TransPay can block it, ask for the admin PIN, or warn you. " +
                    "You can also add trustees: people you trust who get a short SMS when an action goes over your limit. " +
                    "Trustees are only told. They cannot approve or stop anything."
            ),
            Part(
                "The three modes",
                "Standard mode is for normal use on your own phone. Kiosk mode locks the phone to TransPay for a counter " +
                    "or stall. Server mode is for the phone that holds the mobile money SIM: it reads the payment messages " +
                    "and sends them to one paired phone in Standard mode, on the same Wi-Fi or hotspot."
            ),
            Part(
                "Learn and Warn",
                "In Warn you can share a scam you experienced, by typing or with a short voice message. " +
                    "Phone numbers are hidden automatically. Your warning is checked by TransPay before others can see it. " +
                    "Approved warnings from other users appear here in Learn. They are users' experiences, not confirmed fraud records."
            )
        )
    )

    val all: List<Lesson> = listOf(howToUse)

    fun get(id: String) = all.firstOrNull { it.id == id }
}
