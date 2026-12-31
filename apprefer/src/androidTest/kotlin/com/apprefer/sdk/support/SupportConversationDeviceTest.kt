package com.apprefer.sdk.support

import android.os.Parcelable
import android.util.SparseArray
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.apprefer.sdk.AppReferContext
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Moving between conversations in an embedded chat. The view is never attached, so nothing is requested. */
@RunWith(AndroidJUnit4::class)
class SupportConversationDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    @Before fun setUp() { AppReferContext.context = context.applicationContext }

    private fun find(view: View): EditText? = when (view) {
        is EditText -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
        else -> null
    }
    private var AppReferSupportView.typed: String
        get() = requireNotNull(find(this)).text.toString()
        set(value) { requireNotNull(find(this)).setText(value) }
    private fun main(body: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(body)

    @Test fun openingAnotherConversationKeepsEveryDraftWhereItWasWritten() = main {
        val view = AppReferSupportView(context)
        val seen = mutableListOf<String?>()
        view.onConversationChange = { seen.add(it) }
        view.typed = "home"
        view.openConversation("cv_a")
        assertEquals("cv_a", view.visibleConversationId); assertEquals("", view.typed)
        view.typed = "for a"
        view.openConversation("cv_a")
        assertEquals("the one on screen stays as it is", "for a", view.typed)
        view.openConversation("cv_b")
        assertEquals("cv_b", view.visibleConversationId); assertEquals("never moved into another conversation", "", view.typed)
        view.typed = "for b"
        view.openConversation("cv_a")
        assertEquals("for a", view.typed)
        assertTrue(view.goBack())
        assertNull(view.visibleConversationId); assertEquals("home", view.typed)
        view.openConversation("cv_b"); assertEquals("for b", view.typed)
        view.openConversation(" "); assertEquals("cv_b", view.visibleConversationId)
        assertEquals(listOf(null, "cv_a", "cv_b", "cv_a", null, "cv_b"), seen)
    }

    @Test fun anEmbeddedViewWithAnIdComesBackOnTheSameConversationWithItsDrafts() = main {
        val saved = SparseArray<Parcelable>()
        AppReferSupportView(context, "cv_a").apply {
            setId(android.R.id.custom)
            typed = "for a"; openConversation("cv_b"); typed = "for b"
            saveHierarchyState(saved)
        }
        val back = AppReferSupportView(context, "cv_a").apply { setId(android.R.id.custom); restoreHierarchyState(saved) }
        assertEquals("cv_b", back.visibleConversationId); assertEquals("for b", back.typed)
        back.openConversation("cv_a"); assertEquals("for a", back.typed)
    }
}
