package com.cashfree.cashfreetestupi.model

import android.net.Uri
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Locale

/** Parsed `upi://pay?...` (or Cashfree simulator https) deeplink. */
data class UpiPayment(
    val payeeVpa: String = "",
    val payeeName: String = "",
    val amount: String = "",
    val note: String = "",
    val txnRef: String = "",
    val txnId: String = "",
) {

    val displayName: String
        get() = payeeName.ifBlank { payeeVpa.substringBefore('@').ifBlank { "Unknown payee" } }

    val initials: String
        get() {
            val words = displayName.split(' ', '.', '_', '-').filter { it.isNotBlank() }
            val letters = words.take(2).mapNotNull { w -> w.firstOrNull { it.isLetterOrDigit() } }
            return letters.joinToString("").uppercase().ifEmpty { "₹" }
        }

    /** e.g. "₹1,250.00", or null when the link has no (valid) amount. */
    val formattedAmount: String?
        get() = amount.trim().toBigDecimalOrNull()?.let { formatInr(it) }

    companion object {
        private const val SIMULATOR_HOST = "payments-test.cashfree.com"
        private val SIMULATOR_PATHS = listOf(
            "/pgbillpayuiapi/simulator",
            "/subs-checkout/checkout/simulator",
        )

        /** Same links the manifest routes to PaymentActivity. */
        fun isSupported(uri: Uri?): Boolean {
            if (uri == null) return false
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            val path = uri.path.orEmpty()
            return (scheme == "upi" && (host == "pay" || host == "mandate")) ||
                (scheme == "nb" && host == "pay") ||
                (scheme == "https" && host == SIMULATOR_HOST &&
                    SIMULATOR_PATHS.any { path.startsWith(it) })
        }

        fun from(uri: Uri?): UpiPayment {
            if (uri == null || uri.isOpaque) return UpiPayment()
            fun q(vararg keys: String) =
                keys.firstNotNullOfOrNull { uri.getQueryParameter(it)?.takeIf { v -> v.isNotBlank() } }
                    .orEmpty()

            val txnRef = q("tr")
            return UpiPayment(
                payeeVpa = q("pa"),
                payeeName = q("pn"),
                amount = q("am", "amount"),
                note = q("tn"),
                txnRef = txnRef,
                txnId = q("tid", "txnId").ifBlank { txnRef },
            )
        }

        private fun formatInr(value: BigDecimal): String =
            NumberFormat.getCurrencyInstance(Locale("en", "IN")).apply {
                minimumFractionDigits = 2
                maximumFractionDigits = 2
            }.format(value)
    }
}

/** Failure codes accepted by the Cashfree simulate API, with human-readable labels. */
enum class FailureReason(val label: String) {
    FAILED("Generic failure"),
    INSUFFICIENT_FUND("Insufficient funds"),
    INCORRECT_PIN("Incorrect UPI PIN"),
    TRANSACTION_DECLINED_BY_CUSTOMER("Declined by customer"),
    DECLINED_BY_ISSUER_BANK("Declined by issuer bank"),
    ISSUER_NOT_AVAILABLE("Issuer bank not available"),
    DEBIT_FAILED("Debit failed"),
    TRANSACTION_NOT_AUTHORIZED("Transaction not authorised"),
    COLLECT_EXPIRED("Collect request expired"),
    INCORRECT_PID("Incorrect PID");
}
