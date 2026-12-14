package com.hewei.hukori.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.hewei.hukori.model.*
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class CollectionNodeInsertionTest {
    @Test
    fun beginNodeAndConfirmInsertNestedDialogStepAndEnforceCap() = runBlocking {
        val root = Files.createTempDirectory("hukori-collection-node-insert-").toFile()
        try {
            val app: Application = RuntimeEnvironment.getApplication()
            val context = object : ContextWrapper(app) {
                override fun getApplicationContext(): Context = this
                override fun getFilesDir(): File = root
                override fun createDeviceProtectedStorageContext(): Context =
                    object : ContextWrapper(app.createDeviceProtectedStorageContext()) {
                        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                            super.getSharedPreferences(root.name + name, mode)
                    }
            }
            val repo = Repository(context)
            val parentSpec = DialogCapabilities.editorIds(DialogSpec(kind = DialogKind.LIST, title = "主列表"))
            val buttonId = parentSpec.buttons.last().editorId
            val parentDialog = ScriptNode(
                id = "parent-list",
                provider = DialogCapabilities.provider(DialogKind.LIST),
                configuration = DialogCapabilities.config(parentSpec),
            )
            val baseline = RuleDefinition(id = "rule-1", automatic = false, hook = null, actions = listOf(parentDialog))
            val ruleSession = repo.edits.open("new-command", baseline, stored = false)
            val address = "buttons/$buttonId/actions"
            val collectionSession = repo.edits.beginNode(
                parentKey = ruleSession.key,
                fragment = NodeFragment(CapabilityKind.ACTION, node = parentDialog),
                collectionAddress = address,
            )

            // Depth-1 child dialog is allowed inside top-level dialog button steps.
            assertTrue(NodeTree.canAddPresentationChild(collectionSession.child.working.value, parentDialog.id))

            val childSpec = DialogCapabilities.editorIds(DialogSpec(kind = DialogKind.ALERT, title = "子确认框"))
            val childDialog = ScriptNode(
                id = "child-alert",
                provider = DialogCapabilities.provider(DialogKind.ALERT),
                configuration = DialogCapabilities.config(childSpec),
            )
            val insertion = InsertionTarget(
                kind = CapabilityKind.ACTION,
                containerId = parentDialog.id,
                collectionAddress = address,
            )
            val stepSession = repo.edits.beginNode(
                parentKey = collectionSession.key,
                fragment = NodeFragment(CapabilityKind.ACTION, node = childDialog),
                insertion = insertion,
                recentCapability = "builtin.action.dialog.alert",
            )

            // Even before confirming, the depth-1 child dialog inside stepSession already reaches the UI cap!
            assertFalse(NodeTree.canAddPresentationChild(stepSession.child.working.value, childDialog.id))

            // Confirming commits the nested child dialog into the collection session without error.
            stepSession.confirm()

            val updatedParent = NodeTree.find(collectionSession.child.working.value.actions, parentDialog.id)!!
            val committedSteps = EditorCollections.entries(updatedParent, address)
            assertEquals(1, committedSteps.size)
            val committedChild = DialogCapabilities.parse(updatedParent).buttons
                .first { it.editorId == buttonId }.actions.single().node!!
            assertEquals(DialogCapabilities.provider(DialogKind.ALERT), committedChild.provider)

            // After committing, attempting to add a depth-2 dialog inside committedChild is blocked!
            assertFalse(NodeTree.canAddPresentationChild(collectionSession.child.working.value, committedChild.id))

            collectionSession.discard()
            ruleSession.discard()
        } finally {
            root.deleteRecursively()
        }
    }
}
