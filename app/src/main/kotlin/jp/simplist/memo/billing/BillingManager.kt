package jp.simplist.memo.billing

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import jp.simplist.memo.BuildConfig
import jp.simplist.memo.R
import jp.simplist.memo.trial.TrialManager
import java.lang.ref.WeakReference

/**
 * Wraps Google Play Billing v9 for the single one-time-purchase product
 * "permanent_unlock" (¥250, no subscription, no consumption).
 *
 * Shared by every Simplist app (same file, only the package differs).
 *
 * Lifecycle:
 *   - construct (with optional onPurchaseSuccess callback for UI refresh)
 *   - connect()            in Activity.onCreate(); also reconciles silently
 *   - launchPurchase()     when the user taps "購入する"
 *   - queryPurchasesOnce() when the user taps "購入を復元" (shows the result)
 *   - release()            in Activity.onDestroy()
 *
 * 2026-10-21 (all apps): the buy and restore buttons used to do nothing at all
 * when the Play connection had dropped (nothing reconnected until the app was
 * reopened) or when product details had not loaded yet, and restore never said
 * whether it found anything. Both now reconnect on demand, finish the action
 * once connected, and always tell the user the outcome.
 *
 * Entitlement:
 *   A PURCHASED purchase of permanent_unlock is forwarded to
 *   TrialManager.markPurchased() and acknowledged if needed (an unacknowledged
 *   purchase is retried on the next connect). If Play reports no purchase,
 *   a locally cached Pro flag is cleared (refund / chargeback).
 */
class BillingManager(
    context: Context,
    private val onPurchaseSuccess: () -> Unit = {},
) {

    private val appCtx = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private val purchaseListener = PurchasesUpdatedListener { result, purchases ->
        if (result.responseCode == BillingClient.BillingResponseCode.OK && purchases != null) {
            for (p in purchases) handlePurchase(p)
        } else {
            if (BuildConfig.DEBUG) {
                Log.i(TAG, "purchases updated: code=${result.responseCode} ${result.debugMessage}")
            }
            // The user backing out of Play's sheet is not an error.
            if (result.responseCode != BillingClient.BillingResponseCode.USER_CANCELED &&
                result.responseCode != BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED
            ) {
                toast(R.string.billing_unavailable)
            }
            if (result.responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
                // Owned but not recorded locally: pull it in.
                reconcile(userInitiated = false)
            }
        }
    }

    private val client: BillingClient = BillingClient.newBuilder(appCtx)
        .setListener(purchaseListener)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .build()
        )
        .build()

    @Volatile private var connected: Boolean = false
    private var connecting: Boolean = false
    private val onConnected = mutableListOf<() -> Unit>()
    private val onConnectFailed = mutableListOf<() -> Unit>()
    private var productDetails: ProductDetails? = null

    /** Connect and reconcile entitlement silently (call from onCreate). */
    fun connect() {
        ensureConnected(
            then = {
                queryProductDetails()
                reconcile(userInitiated = false)
            },
            onFail = {},
        )
    }

    fun release() {
        main.removeCallbacksAndMessages(null)
        try { client.endConnection() } catch (_: Exception) {}
        connected = false
        connecting = false
        onConnected.clear()
        onConnectFailed.clear()
    }

    /**
     * Returns the localized formatted price string from Google Play
     * (e.g. "¥250", "$1.99") or null if product details have not been loaded
     * yet. Callers provide a fallback for the pre-load window.
     */
    fun formattedPrice(): String? =
        productDetails?.oneTimePurchaseOfferDetails?.formattedPrice

    /**
     * "購入を復元": ask Play for this account's purchases and tell the user what
     * happened. (The silent startup check is [connect].)
     */
    fun queryPurchasesOnce() {
        if (!connected) toast(R.string.billing_connecting)
        ensureConnected(
            then = { reconcile(userInitiated = true) },
            onFail = { toast(R.string.billing_unavailable) },
        )
    }

    /**
     * Open Play's purchase sheet. Reconnects and loads product details first
     * when needed, so the first tap always leads somewhere. Returns false only
     * when there is no usable activity; every other failure is reported to the
     * user here, so callers need not show their own error.
     */
    fun launchPurchase(activity: Activity): Boolean {
        if (activity.isFinishing) return false
        val ref = WeakReference(activity)
        if (!connected || productDetails == null) toast(R.string.billing_connecting)
        ensureConnected(
            then = {
                withProductDetails { details ->
                    val act = ref.get()
                    if (act == null || act.isFinishing) return@withProductDetails
                    if (details == null) {
                        toast(R.string.billing_unavailable)
                        return@withProductDetails
                    }
                    val params = BillingFlowParams.newBuilder()
                        .setProductDetailsParamsList(
                            listOf(
                                BillingFlowParams.ProductDetailsParams.newBuilder()
                                    .setProductDetails(details)
                                    .build()
                            )
                        )
                        .build()
                    val result = client.launchBillingFlow(act, params)
                    if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                        if (BuildConfig.DEBUG) {
                            Log.w(TAG, "launchBillingFlow failed: ${result.responseCode} ${result.debugMessage}")
                        }
                        if (result.responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
                            reconcile(userInitiated = true)
                        } else {
                            toast(R.string.billing_unavailable)
                        }
                    }
                }
            },
            onFail = { toast(R.string.billing_unavailable) },
        )
        return true
    }

    // ---- internals ----

    private fun ensureConnected(then: () -> Unit, onFail: () -> Unit) {
        main.post {
            if (connected && client.isReady) {
                then()
                return@post
            }
            connected = false
            onConnected += then
            onConnectFailed += onFail
            if (connecting) return@post
            connecting = true
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    main.post {
                        connecting = false
                        val ok = result.responseCode == BillingClient.BillingResponseCode.OK
                        connected = ok
                        val run = if (ok) onConnected.toList() else onConnectFailed.toList()
                        onConnected.clear()
                        onConnectFailed.clear()
                        if (!ok && BuildConfig.DEBUG) {
                            Log.w(TAG, "billing setup failed: ${result.responseCode} ${result.debugMessage}")
                        }
                        run.forEach { it() }
                    }
                }

                override fun onBillingServiceDisconnected() {
                    // Next action reconnects through ensureConnected().
                    main.post {
                        connected = false
                        connecting = false
                    }
                }
            })
        }
    }

    private fun withProductDetails(block: (ProductDetails?) -> Unit) {
        productDetails?.let { block(it); return }
        queryProductDetails(block)
    }

    private fun queryProductDetails(after: ((ProductDetails?) -> Unit)? = null) {
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                listOf(
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(PRODUCT_UNLOCK)
                        .setProductType(BillingClient.ProductType.INAPP)
                        .build()
                )
            )
            .build()
        client.queryProductDetailsAsync(params) { result, queryResult ->
            val list = queryResult.productDetailsList
            val details = if (result.responseCode == BillingClient.BillingResponseCode.OK && list.isNotEmpty()) {
                list.first()
            } else {
                if (BuildConfig.DEBUG) {
                    Log.w(TAG, "queryProductDetails failed: ${result.responseCode} ${result.debugMessage}")
                }
                null
            }
            main.post {
                if (details != null) productDetails = details
                after?.invoke(details)
            }
        }
    }

    /** Reconcile the local Pro flag with Play. */
    private fun reconcile(userInitiated: Boolean) {
        client.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder()
                .setProductType(BillingClient.ProductType.INAPP)
                .build()
        ) { result, purchases ->
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                if (userInitiated) toast(R.string.billing_unavailable)
                return@queryPurchasesAsync
            }
            var foundActive = false
            for (p in purchases) {
                if (PRODUCT_UNLOCK !in p.products) continue
                if (p.purchaseState == Purchase.PurchaseState.PURCHASED) {
                    foundActive = true
                    handlePurchase(p)
                }
            }
            if (!foundActive && TrialManager.get().isPurchased()) {
                TrialManager.get().clearPurchase()
            }
            if (userInitiated) {
                toast(if (foundActive) R.string.restore_done else R.string.restore_none)
            }
        }
    }

    private fun handlePurchase(purchase: Purchase) {
        if (PRODUCT_UNLOCK !in purchase.products) return
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) return
        // Fire the success callback only when this actually unlocks the app.
        // The silent startup check sees the same purchase on every launch,
        // and calling back each time showed "purchase complete" on every open.
        val wasPurchased = TrialManager.get().isPurchased()
        TrialManager.get().markPurchased(purchase.purchaseToken, purchase.orderId)
        if (!wasPurchased) main.post { onPurchaseSuccess() }
        if (!purchase.isAcknowledged) {
            client.acknowledgePurchase(
                AcknowledgePurchaseParams.newBuilder()
                    .setPurchaseToken(purchase.purchaseToken)
                    .build()
            ) { ackResult ->
                if (ackResult.responseCode != BillingClient.BillingResponseCode.OK &&
                    BuildConfig.DEBUG
                ) {
                    Log.w(TAG, "acknowledge failed: ${ackResult.responseCode} ${ackResult.debugMessage}")
                }
            }
        }
    }

    private fun toast(resId: Int) {
        main.post { Toast.makeText(appCtx, resId, Toast.LENGTH_LONG).show() }
    }

    companion object {
        private const val TAG = "BillingManager"
        const val PRODUCT_UNLOCK = "permanent_unlock"
    }
}
