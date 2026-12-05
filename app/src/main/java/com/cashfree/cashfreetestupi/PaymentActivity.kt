package com.cashfree.cashfreetestupi

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.cashfree.cashfreetestupi.databinding.ActivityPaymentBinding
import com.cashfree.cashfreetestupi.databinding.ItemDetailRowBinding
import com.cashfree.cashfreetestupi.model.EntitySimulation
import com.cashfree.cashfreetestupi.model.FailureReason
import com.cashfree.cashfreetestupi.model.SimulateRequest
import com.cashfree.cashfreetestupi.model.UpiPayment
import com.cashfree.cashfreetestupi.network.ApiClient
import com.cashfree.cashfreetestupi.network.NetworkConnectivityUtil
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Handles `upi://pay` deeplinks (from merchant apps or the scanner) and lets the
 * tester resolve the payment as success / failure via the Cashfree simulate API.
 */
class PaymentActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPaymentBinding
    private var payment = UpiPayment()
    private var selectedReason = FailureReason.FAILED
    private var isProcessing = false

    /** Non-null once the result screen is showing; returned to the caller on Done/back. */
    private var resultStatus: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPaymentBinding.inflate(layoutInflater)
        setContentView(binding.root)
        padForSystemBars()

        payment = UpiPayment.from(intent?.data)

        binding.toolbar.setNavigationOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        bindPayment()
        setupResultSelector()
        setupFailureReasons()
        binding.btnPay.setOnClickListener { pay() }
        binding.btnDone.setOnClickListener { resultStatus?.let(::sendStatus) }
    }

    // region UI setup

    private fun bindPayment() = with(binding) {
        tvAvatar.text = payment.initials
        tvPayeeName.text = payment.displayName
        tvPayeeVpa.text = payment.payeeVpa
        layoutVpa.visibility = if (payment.payeeVpa.isBlank()) View.GONE else View.VISIBLE

        tvAmount.text = payment.formattedAmount ?: getString(R.string.amount_not_set)
        if (payment.formattedAmount == null) {
            tvAmount.textSize = 24f
            tvAmount.setTextColor(ContextCompat.getColor(this@PaymentActivity, R.color.text_secondary))
        }

        tvNote.text = payment.note
        tvNote.visibility = if (payment.note.isBlank()) View.GONE else View.VISIBLE

        bindRow(rowVpa, R.string.detail_vpa, payment.payeeVpa)
        bindRow(rowTid, R.string.detail_tid, payment.txnId)
        bindRow(rowTr, R.string.detail_tr, payment.txnRef)

        if (payment.txnId.isNotBlank()) {
            rowTid.ivAction.visibility = View.VISIBLE
            rowTid.root.setOnClickListener { copyToClipboard(payment.txnId) }
        }
    }

    private fun bindRow(row: ItemDetailRowBinding, label: Int, value: String) {
        row.tvLabel.setText(label)
        row.tvValue.text = value
        row.root.visibility = if (value.isBlank()) View.GONE else View.VISIBLE
    }

    private fun setupResultSelector() {
        binding.toggleResult.addOnButtonCheckedListener { _, _, isChecked ->
            if (isChecked) updatePayButton()
        }
        updatePayButton()
    }

    private fun setupFailureReasons() {
        val reasons = FailureReason.values()
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, reasons.map { it.label })
        binding.actvFailureReason.setAdapter(adapter)
        binding.actvFailureReason.setText(selectedReason.label, false)
        binding.actvFailureReason.setOnItemClickListener { _, _, position, _ ->
            selectedReason = reasons[position]
        }
    }

    private fun isSuccessSelected() = binding.toggleResult.checkedButtonId == R.id.btn_success

    private fun updatePayButton() {
        val success = isSuccessSelected()
        binding.tilFailureReason.visibility = if (success) View.GONE else View.VISIBLE
        binding.btnPay.text = when {
            !success -> getString(R.string.simulate_failure)
            payment.formattedAmount != null -> getString(R.string.pay_amount, payment.formattedAmount)
            else -> getString(R.string.pay_no_amount)
        }
        binding.btnPay.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (success) R.color.brand else R.color.failure)
        )
    }

    // endregion

    // region Payment flow

    private fun pay() {
        if (isSuccessSelected()) {
            simulate(STATUS_SUCCESS, errorCode = null, showResult = true)
        } else {
            simulate(STATUS_FAILED, errorCode = selectedReason, showResult = true)
        }
    }

    /**
     * Calls the sandbox simulate API. Any API/network error resolves the payment as FAILED
     * (same as before), surfacing the server message on the result screen.
     */
    private fun simulate(status: String, errorCode: FailureReason?, showResult: Boolean) {
        if (!NetworkConnectivityUtil.isNetworkConnected(this)) {
            Snackbar.make(binding.root, R.string.no_internet, Snackbar.LENGTH_LONG).show()
            return
        }
        setProcessing(true)
        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    val response = ApiClient.apiService.simulateStatus(
                        HashMap(),
                        SimulateRequest(
                            entity = "PAYMENTS",
                            entityId = payment.txnId,
                            entitySimulation = EntitySimulation(
                                paymentStatus = status,
                                paymentErrorCode = errorCode?.name
                            )
                        )
                    )
                    if (response.isSuccessful) null
                    else parseError(response.errorBody()?.string(), response.code())
                }.getOrElse { it.message ?: "Something went wrong" }
            }
            setProcessing(false)

            val finalStatus = if (error == null) status else STATUS_FAILED
            if (showResult) {
                showResult(finalStatus, reason = error ?: errorCode?.label)
            } else {
                error?.let { Toast.makeText(this@PaymentActivity, it, Toast.LENGTH_LONG).show() }
                sendStatus(finalStatus)
            }
        }
    }

    private fun parseError(body: String?, code: Int): String {
        val message = body?.let { runCatching { JSONObject(it).optString("message") }.getOrNull() }
        return message?.takeIf { it.isNotBlank() } ?: body?.takeIf { it.isNotBlank() }
        ?: "Simulation failed (HTTP $code)"
    }

    private fun setProcessing(processing: Boolean) {
        isProcessing = processing
        binding.tvProcessingAmount.text = payment.formattedAmount
            ?.let { "$it to ${payment.displayName}" }
            ?: getString(R.string.to_payee, payment.displayName)
        binding.layoutProcessing.visibility = if (processing) View.VISIBLE else View.GONE
    }

    private fun showResult(status: String, reason: String?) {
        resultStatus = status
        val success = status == STATUS_SUCCESS
        val color = ContextCompat.getColor(this, if (success) R.color.success else R.color.failure)

        with(binding) {
            layoutResult.setBackgroundColor(color)
            ivResultIcon.setImageResource(if (success) R.drawable.ic_check else R.drawable.ic_close)
            ivResultIcon.imageTintList = ColorStateList.valueOf(color)
            tvResultTitle.setText(if (success) R.string.payment_successful else R.string.payment_failed)

            tvResultAmount.text = payment.formattedAmount
            tvResultAmount.visibility = if (payment.formattedAmount == null) View.GONE else View.VISIBLE
            tvResultPayee.text = getString(
                if (success) R.string.paid_to else R.string.to_payee, payment.displayName
            )

            tvResultReason.text = reason
            tvResultReason.visibility = if (!success && !reason.isNullOrBlank()) View.VISIBLE else View.GONE

            tvResultMeta.text = payment.txnId.takeIf { it.isNotBlank() }
                ?.let { getString(R.string.result_txn_id, it) }
            tvResultMeta.visibility = if (payment.txnId.isBlank()) View.GONE else View.VISIBLE
            btnDone.setTextColor(color)
            btnDone.backgroundTintList = ColorStateList.valueOf(Color.WHITE)

            layoutResult.alpha = 0f
            layoutResult.visibility = View.VISIBLE
            layoutResult.animate().alpha(1f).setDuration(200).start()

            resultIconContainer.scaleX = 0f
            resultIconContainer.scaleY = 0f
            resultIconContainer.animate()
                .scaleX(1f).scaleY(1f)
                .setStartDelay(120)
                .setDuration(450)
                .setInterpolator(OvershootInterpolator(2.5f))
                .start()
        }

        window.statusBarColor = color
        window.decorView.setBackgroundColor(color) // Android 15+: the status bar strip shows this
        WindowInsetsControllerCompat(window, binding.root).isAppearanceLightStatusBars = false
    }

    private fun handleBack() {
        when {
            isProcessing -> Snackbar.make(binding.root, R.string.processing_wait, Snackbar.LENGTH_SHORT).show()
            resultStatus != null -> sendStatus(resultStatus!!)
            else -> confirmCancel()
        }
    }

    private fun confirmCancel() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.cancel_title)
            .setMessage(R.string.cancel_body)
            .setCancelable(false)
            .setPositiveButton(R.string.cancel_confirm) { _, _ ->
                if (payment.txnId.isBlank()) {
                    sendStatus(STATUS_FAILED)
                } else {
                    simulate(
                        STATUS_FAILED,
                        FailureReason.TRANSACTION_DECLINED_BY_CUSTOMER,
                        showResult = false
                    )
                }
            }
            .setNegativeButton(R.string.cancel_keep, null)
            .show()
    }

    private fun sendStatus(status: String) {
        val data = Intent().putExtras(Bundle().apply {
            putString("status", status)
            putString("txnId", payment.txnId)
            putString("txnRef", payment.txnRef)
        })
        setResult(RESULT_OK, data)
        finish()
    }

    // endregion

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Transaction ID", text))
        Snackbar.make(binding.root, R.string.copied, Snackbar.LENGTH_SHORT).show()
    }

    private companion object {
        const val STATUS_SUCCESS = "SUCCESS"
        const val STATUS_FAILED = "FAILED"
    }
}
