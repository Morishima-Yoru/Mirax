package me.trinitrix.mirax.mock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug-only bridge from a mock scenario request to the real projection UI.
 *
 * The receiver re-checks the shared admission rule at launch time: when the
 * app is busy with advertising, negotiation or projection, or when the
 * requested scenario is malformed, it does nothing and leaves the live
 * session untouched.
 */
class MockProjectionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MockProjection.ACTION) return
        val scenario = MockProjection.Scenario.fromWire(
            intent.getStringExtra(MockProjection.EXTRA_SCENARIOS),
        ) ?: return
        MockProjection.present(context, scenario)
    }
}
