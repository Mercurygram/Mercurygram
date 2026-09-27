package it.belloworld.mercurygram.folders

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.telegram.messenger.MessagesController
import org.telegram.utils.server.config.ConfigInt

/**
 * A server folder takes pinned plus included chats up to the chats-per-folder
 * limit, and its pinned chats are already part of alwaysShow, so the pin check
 * on a folder tab must not count them twice.
 */
class MgFolderPinsTest {

    private val mc = MessagesController.getInstance(0)
    private val saved = IntArray(2)
    private lateinit var savedChats: List<Pair<Boolean, Int>>

    // The chats-per-folder limits are server config with no public setter, so
    // the test writes the loaded value the way the preferences load does.
    private fun ConfigInt.state(): Pair<Boolean, Int> =
        field("hasValue").getBoolean(this) to field("value").getInt(this)

    private fun ConfigInt.setState(state: Pair<Boolean, Int>) {
        field("value").setInt(this, state.second)
        field("hasValue").setBoolean(this, state.first)
    }

    private fun ConfigInt.field(name: String) =
        javaClass.getDeclaredField(name).apply { isAccessible = true }

    @Before
    fun setLimits() {
        savedChats = listOf(mc.config.dialogFiltersChatsLimitDefault.state(), mc.config.dialogFiltersChatsLimitPremium.state())
        saved[0] = mc.maxFolderPinnedDialogsCountDefault
        saved[1] = mc.maxFolderPinnedDialogsCountPremium
        mc.config.dialogFiltersChatsLimitDefault.setState(true to 100)
        mc.config.dialogFiltersChatsLimitPremium.setState(true to 200)
        mc.maxFolderPinnedDialogsCountDefault = 100
        mc.maxFolderPinnedDialogsCountPremium = 200
    }

    @After
    fun restoreLimits() {
        mc.config.dialogFiltersChatsLimitDefault.setState(savedChats[0])
        mc.config.dialogFiltersChatsLimitPremium.setState(savedChats[1])
        mc.maxFolderPinnedDialogsCountDefault = saved[0]
        mc.maxFolderPinnedDialogsCountPremium = saved[1]
    }

    private fun folder(id: Int, included: Int) = MessagesController.DialogFilter().apply {
        this.id = id
        for (i in 1..included) alwaysShow.add(i.toLong())
    }

    /** The check DialogsActivity runs before pinning. */
    private fun canPin(premium: Boolean, filter: MessagesController.DialogFilter, pinned: Int, newPins: Int, alreadyAdded: Int = 0): Boolean {
        val max = MgFolders.maxPinned(mc, premium, filter, pinned)
        return newPins + pinned - alreadyAdded <= max
    }

    @Test
    fun serverFolderCountsPinsOnce() {
        assertTrue(canPin(false, folder(2, 95), pinned = 6, newPins = 1))
        assertTrue(canPin(false, folder(2, 99), pinned = 6, newPins = 1))
        assertFalse(canPin(false, folder(2, 99), pinned = 6, newPins = 2))
    }

    @Test
    fun pinningAnIncludedChatAddsNothing() {
        assertTrue(canPin(false, folder(2, 100), pinned = 6, newPins = 1, alreadyAdded = 1))
    }

    @Test
    fun premiumUsesThePremiumChatsLimit() {
        assertTrue(canPin(true, folder(2, 150), pinned = 6, newPins = 1))
        assertFalse(canPin(false, folder(2, 150), pinned = 6, newPins = 1))
    }

    @Test
    fun mercurygramFolderHasNoChatLimit() {
        assertTrue(canPin(false, folder(-3, 300), pinned = 6, newPins = 1))
    }
}
