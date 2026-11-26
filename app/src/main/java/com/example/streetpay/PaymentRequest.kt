package com.example.streetpay

data class PaymentRequest(
    val number: String,
    val amount: String,
    val reference: String,
    val pin: String
)

