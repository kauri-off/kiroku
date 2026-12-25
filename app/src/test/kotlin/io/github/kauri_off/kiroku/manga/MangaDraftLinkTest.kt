package io.github.kauri_off.kiroku.manga

import android.content.Intent
import androidx.activity.ComponentDialog
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import io.github.kauri_off.kiroku.MainActivity
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.fixtures.FixtureAnime
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.link.Link
import io.github.kauri_off.kiroku.core.link.readLink
import io.github.kauri_off.kiroku.core.repository.MangaListEditResult
import io.github.kauri_off.kiroku.notify.tapIntent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = StartedByOwnedMangaLinkApplication::class, qualifiers = "en-w411dp-h891dp")
class MangaDraftLinkTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val app get() = RuntimeEnvironment.getApplication() as StartedByOwnedMangaLinkApplication
    private val anime = FixtureAnime.exactToWatch
    private val title get() = compose.onNode(isHeading() and hasText(anime.titles.romaji))
    private val chapters get() = compose.onNodeWithContentDescription("Chapters read")
    private val confirmation get() = compose.onNodeWithText("Discard changes?")

    private fun edit() {
        compose.onNodeWithText("Add to list").performClick()
        compose.onNodeWithText("Change").performClick()
        chapters.assertTextContains("12")
    }

    private fun changeChapters() {
        edit()
        compose.onNodeWithContentDescription("Plus one chapter").performClick()
        chapters.assertTextContains("13")
    }

    private fun dismissSheet() {
        val handle = compose.activity.getString(androidx.compose.material3.R.string.m3c_bottom_sheet_drag_handle_description)
        compose.onNodeWithContentDescription(handle).performSemanticsAction(SemanticsActions.Dismiss)
    }

    private fun animeLink() {
        app.links.opened(checkNotNull(readLink("https://myanimelist.net/anime/${anime.id.value}")))
    }

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
    }

    @Test
    fun keepingTheDraftCancelsTheLinkEvenAfterALaterDiscard() {
        changeChapters()
        animeLink()
        confirmation.assertExists()
        title.assertDoesNotExist()
        compose.onNodeWithText("Keep editing").performClick()
        chapters.assertTextContains("13")
        assertNull(app.links.link.value)
        dismissSheet()
        compose.onNodeWithText("Discard").performClick()
        chapters.assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        compose.onNode(isHeading() and hasText(mangaFixture.titles.romaji)).assertExists()
        title.assertDoesNotExist()
    }

    @Test
    fun aNotificationWaitsForDiscardOfInvalidInputAndOpensOnceAcrossRecreation() {
        edit()
        chapters.performTextReplacement("2147483648")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        val tap = ReflectionHelpers.ClassParameter.from(Intent::class.java, tapIntent(app, anime.id))
        compose.activityRule.scenario.onActivity { ReflectionHelpers.callInstanceMethod<Unit>(it, "onNewIntent", tap) }
        confirmation.assertExists()
        compose.activityRule.scenario.recreate()
        chapters.assertTextContains("2147483648")
        title.assertDoesNotExist()
        compose.onNodeWithText("Discard").performClick()
        title.assertExists()
        chapters.assertDoesNotExist()
        back()
        compose.onNodeWithText("Anime").assertIsSelected()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("Anime").assertIsSelected()
        assertNull(app.links.link.value)
    }

    @Test
    fun theLatestLinkReplacesTheTargetOfAnOpenConfirmation() {
        changeChapters()
        animeLink()
        confirmation.assertExists()
        val profile = Fixtures.reference.otherUserName
        app.links.opened(Link.Profile(profile))
        confirmation.assertExists()
        compose.onNodeWithText(profile).assertDoesNotExist()
        compose.onNodeWithText("Discard").performClick()
        compose.onNodeWithText(profile).assertExists()
        title.assertDoesNotExist()
        back()
        compose.onNodeWithText(Fixtures.reference.user.name).assertExists()
        back()
        compose.onNodeWithText("Anime").assertIsSelected()
    }

    private fun editFromList() {
        compose.onNodeWithText("Add to list").performClick()
        compose.onNodeWithText("Added to Planned").assertExists()
        back()
        compose.onNodeWithText("Manga").performClick()
        compose.onNodeWithText("Planned").performClick()
        compose
            .onNode(hasText(mangaFixture.titles.romaji) and SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
            .performSemanticsAction(SemanticsActions.OnLongClick)
        chapters.assertTextContains("12")
    }

    @Test
    fun aLinkDuringListDismissalSurvivesRecreationWhileTheSheetCloses() {
        editFromList()
        compose.onNodeWithContentDescription("Plus one chapter").performClick()
        dismissSheet()
        confirmation.assertExists()
        animeLink()
        chapters.assertTextContains("13")
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Discard").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.activityRule.scenario.recreate()
        compose.mainClock.autoAdvance = true
        title.assertExists()
        back()
        compose.onNodeWithText("Manga").assertIsSelected()
        compose.onNodeWithText("Planned").assertIsSelected()
    }

    @Test
    fun backFromTheDialogCancelsALinkDeliveredWhileStoppedAcrossRecreation() {
        changeChapters()
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        animeLink()
        scenario.recreate()
        scenario.moveToState(Lifecycle.State.RESUMED)
        confirmation.assertExists()
        compose.runOnUiThread { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        confirmation.assertDoesNotExist()
        chapters.assertTextContains("13")
        assertNull(app.links.link.value)
        dismissSheet()
        compose.onNodeWithText("Discard").performClick()
        compose.onNode(isHeading() and hasText(mangaFixture.titles.romaji)).assertExists()
    }

    @Test
    fun signOutRetiresTheDraftAndItsLink() {
        changeChapters()
        animeLink()
        confirmation.assertExists()
        compose.activityRule.scenario.recreate()
        confirmation.assertExists()
        chapters.assertTextContains("13")
        runBlocking { app.graph.session.signOut() }
        compose.onNodeWithText("Sign in").assertExists()
        confirmation.assertDoesNotExist()
        chapters.assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("Anime").assertIsSelected()
        title.assertDoesNotExist()
        assertNull(app.links.link.value)
    }

    private fun decision(label: String): () -> Boolean {
        val button = compose.onNodeWithText(label).fetchSemanticsNode().config
        return checkNotNull(button[SemanticsActions.OnClick].action)
    }

    private fun decideWithAnotherLinkPending(decide: () -> Unit) {
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread {
            app.links.opened(Link.Profile(Fixtures.reference.otherUserName))
            decide()
        }
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun keepEditingCancelsTheLatestLinkBeforeTheNextFrameButNotALaterArrival() {
        changeChapters()
        animeLink()
        confirmation.assertExists()
        val keep = decision("Keep editing")
        decideWithAnotherLinkPending { keep() }
        confirmation.assertDoesNotExist()
        chapters.assertTextContains("13")
        assertNull(app.links.link.value)
        animeLink()
        confirmation.assertExists()
        compose.onNodeWithText("Discard").performClick()
        title.assertExists()
    }

    @Test
    fun backCancelsTheLatestLinkBeforeTheNextFrame() {
        changeChapters()
        animeLink()
        confirmation.assertExists()
        decideWithAnotherLinkPending { (ShadowDialog.getLatestDialog() as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        confirmation.assertDoesNotExist()
        chapters.assertTextContains("13")
        assertNull(app.links.link.value)
    }

    @Test
    fun discardTakesTheLatestLinkBeforeTheNextFrame() {
        changeChapters()
        animeLink()
        confirmation.assertExists()
        val discard = decision("Discard")
        decideWithAnotherLinkPending {
            discard()
            assertNull(app.links.link.value)
        }
        compose.onNodeWithText(Fixtures.reference.otherUserName).assertExists()
        title.assertDoesNotExist()
        chapters.assertDoesNotExist()
    }

    private fun recreateWithLink(link: Link) {
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        app.links.opened(link)
        scenario.recreate()
        scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
    }

    @Test
    fun aCleanEditorDoesNotRestoreTheListBeforeTheLinkedPage() {
        editFromList()
        val before = app.listCompositions
        recreateWithLink(Link.Title(anime.id))
        title.assertExists()
        assertEquals(before, app.listCompositions)
        chapters.assertDoesNotExist()
        assertNull(app.links.link.value)
    }

    @Test
    fun aSubmittedEditorDoesNotRestoreTheListBeforeTheLinkedPage() {
        editFromList()
        val answer = CompletableDeferred<MangaListEditResult>()
        app.personalManga.editAnswer = answer
        compose.onNodeWithContentDescription("Plus one chapter").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitForIdle()
        val before = app.listCompositions
        recreateWithLink(Link.Title(anime.id))
        title.assertExists()
        assertEquals(before, app.listCompositions)
        chapters.assertDoesNotExist()
        assertNull(app.links.link.value)
        answer.complete(MangaListEditResult.Failed(DataError.Refused))
        compose.onNodeWithText("Could not save").assertExists()
    }

    @Test
    fun aLinkToTheSamePageRetiresACleanEditorOnRecreation() {
        edit()
        recreateWithLink(Link.MangaTitle(mangaFixture.id))
        compose.onNode(isHeading() and hasText(mangaFixture.titles.romaji)).assertExists()
        chapters.assertDoesNotExist()
        assertNull(app.links.link.value)
        back()
        compose.onNodeWithText("Anime").assertIsSelected()
    }

    @Test
    fun aCleanEditorDoesNotDelayALink() {
        edit()
        animeLink()
        title.assertExists()
        chapters.assertDoesNotExist()
        confirmation.assertDoesNotExist()
    }
}
