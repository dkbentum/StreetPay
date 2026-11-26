package com.example.streetpay

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

object PaymentCoordinator {
    fun startPayment(context: Context, request: PaymentRequest): Result<Unit> {
        return runCatching {
            UssdSessionStore.start(context, request)
            val ussdCode = Uri.encode("*170#")
            val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$ussdCode")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.onFailure {
            Log.e("PaymentCoordinator", "Unable to start USSD session", it)
            UssdSessionStore.clear(context)
        }
    }
}

