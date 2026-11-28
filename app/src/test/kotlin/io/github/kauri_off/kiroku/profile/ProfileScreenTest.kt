package io.github.kauri_off.kiroku.profile

import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.InternalRoborazziApi
import com.github.takahirom.roborazzi.fetchRobolectricWindowRoots
import io.github.kauri_off.kiroku.core.error.DataError
import io.github.kauri_off.kiroku.core.fixtures.Fixtures
import io.github.kauri_off.kiroku.core.statistics.statisticsOf
import io.github.kauri_off.kiroku.design.composeRule
import io.github.kauri_off.kiroku.design.registered
import io.github.kauri_off.kiroku.design.theme.KirokuTheme
import io.github.kauri_off.kiroku.design.theme.Spacing
import io.github.kauri_off.kiroku.title.roundedHalfUp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "en-w411dp-h891dp-xhdpi")
class ProfileScreenTest {
    private val compose = composeRule()

    @get:Rule
    val rule: TestRule = registered(compose)

    private val fixtures = ProfileFixtureStates
    private val events = mutableListOf<ProfileEvent>()

    private fun show(state: ProfileState) =
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) { ProfileScreen(state, { events += it }, SnackbarHostState()) }
        }

    @Test
    fun theOwnProfileShowsItsNameStatisticsAndRows() {
        show(fixtures.me())
        compose.onNodeWithTag(ProfileTags.avatar, useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("kiroku_demo").assertExists()
        compose.onNodeWithText("Joined\u00A02019").assertExists()
        for (caption in listOf("Completed", "Days watched", "Mean score", "Titles", "Episodes", "Scored")) {
            compose.onAllNodesWithText(caption, useUnmergedTree = true).onFirst().assertExists()
        }
        for (number in listOf("24.4", "7.43", "31", "1,468", "7")) compose.onNodeWithText(number, useUnmergedTree = true).assertExists()
        compose.onNodeWithText("By status").assertExists()
        for (status in listOf("Watching", "On hold", "Dropped", "Planned")) {
            compose.onNodeWithContentDescription(status, substring = true).assertExists()
        }
        compose.onNodeWithTag(ProfileTags.page).performScrollToNode(hasText("Open another profile"))
        val rows =
            listOf(
                "Score distribution, 7\u00A0of\u00A031 scored",
                "Genres, Fantasy, Comedy, Drama",
                "Formats and years, TV\u00A023\u00A0· 2004–2027",
            )
        for (row in rows) compose.onNodeWithContentDescription(row).assertExists()
        compose.onNodeWithText("Open another profile").performClick()
        compose.onNodeWithText("View list").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        assertEquals(listOf(ProfileEvent.OpenSettings, ProfileEvent.StartOpenProfile()), events)
    }

    @Test
    @Config(qualifiers = "en-w411dp-h640dp-xhdpi")
    fun theOwnHeaderAppearsAtTheTopWhenItArrivesAfterTheStatistics() {
        var state by mutableStateOf(fixtures.me(ProfileContent.Shown(null, fixtures.set.userStatistics)))
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) {
                ProfileScreen(state, { events += it }, SnackbarHostState())
            }
        }
        compose.onNodeWithText("Days watched").assertIsDisplayed()
        compose.onNodeWithText("kiroku_demo").assertDoesNotExist()

        compose.runOnIdle { state = fixtures.me() }

        compose.onNodeWithText("kiroku_demo").assertIsDisplayed()
        compose.onNodeWithText("Joined\u00A02019").assertIsDisplayed()
        val page = compose.onNodeWithTag(ProfileTags.page).getUnclippedBoundsInRoot()
        val avatar = compose.onNodeWithTag(ProfileTags.avatar, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(page.top + Spacing.s, avatar.top)
    }

    @Test
    fun anotherUserIsNamedInTheBarWithBackAndOffersTheirList() {
        show(fixtures.of(fixtures.otherName, fixtures.other))
        compose.onNodeWithText(fixtures.otherName).assertExists()
        compose.onNodeWithTag(ProfileTags.avatar, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Joined", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()
        compose.onNodeWithText("Open another profile").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("View list").performClick()
        compose.onNodeWithTag(ProfileTags.page).performScrollToNode(hasContentDescription("Genres", substring = true))
        compose.onNodeWithContentDescription("Genres", substring = true).performClick()
        assertEquals(listOf(ProfileEvent.Back, ProfileEvent.ViewList, ProfileEvent.OpenStatistics(ProfileStatistics.Genres)), events)
    }

    @Test
    fun aListWithNothingOnItHasNoMeanScoreAndNothingToOpenButAnotherProfile() {
        show(fixtures.me(ProfileContent.Shown(fixtures.set.user, fixtures.nothing)))
        compose.onAllNodesWithText("0", useUnmergedTree = true).onFirst().assertExists()
        compose.onNodeWithText("0.0", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("No mean score", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Nothing on the list yet").assertExists()
        compose.onNodeWithText("By status").assertDoesNotExist()
        compose.onNodeWithContentDescription("Genres", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Open another profile").assertExists()
    }

    @Test
    fun aListWithNothingScoredSaysSo() {
        show(fixtures.me(fixtures.nothingScored))
        compose.onNodeWithContentDescription("No mean score", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Score distribution, Nothing scored").assertExists()
    }

    // A caption that wraps under a centred number keeps to the number's axis.
    @Test
    @Config(qualifiers = "ru-w360dp-h640dp-xhdpi", fontScale = 1.3f)
    fun aWrappedCaptionUnderACentredNumberIsCentred() {
        show(fixtures.of(fixtures.otherName, fixtures.otherFew))
        val results = mutableListOf<TextLayoutResult>()
        compose
            .onNodeWithText("Дней просмотра", useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action!!
            .invoke(results)
        val layout = results.single()
        assertTrue(layout.lineCount > 1)
        val centres = (0 until layout.lineCount).map { (layout.getLineLeft(it) + layout.getLineRight(it)) / 2 }
        assertTrue("$centres", centres.all { abs(it - centres[0]) < 1f })
    }

    // The first node with [text]: the summary's, above the status bar of the same name.
    private fun top(text: String) =
        compose
            .onAllNodesWithText(text, useUnmergedTree = true)
            .onFirst()
            .fetchSemanticsNode()
            .boundsInRoot

    private fun stacked(): Boolean = top("24.4").top >= top("Completed").bottom

    @Test
    fun theThreeNumbersShareOneRow() {
        show(fixtures.me())
        assertFalse(stacked())
        assertEquals(top("6").top, top("7.43").top)
    }

    @Test
    @Config(fontScale = 1.3f)
    fun theThreeNumbersShareOneRowBelowLargeText() {
        show(fixtures.me())
        assertFalse(stacked())
    }

    @Test
    @Config(fontScale = 1.45f)
    fun theThreeNumbersShareOneRowJustBelowLargeText() {
        show(fixtures.me())
        assertFalse(stacked())
    }

    @Test
    @Config(fontScale = 1.5f)
    fun withLargeTextTheThreeNumbersAreStacked() {
        show(fixtures.me())
        assertTrue(stacked())
        assertTrue(top("7.43").top >= top("Days watched").bottom)
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h640dp-xhdpi", fontScale = 1.3f)
    fun noCaptionInTheRowBreaksInsideAWord() {
        show(fixtures.me())
        for (caption in listOf("Просмотрено", "Дней просмотра", "Средняя оценка", "Тайтлы", "Серии", "Оценено")) {
            val results = mutableListOf<TextLayoutResult>()
            compose
                .onAllNodesWithText(caption, useUnmergedTree = true)
                .onFirst()
                .fetchSemanticsNode()
                .config[SemanticsActions.GetTextLayoutResult]
                .action!!
                .invoke(results)
            val layout = results.single()
            val breaks = (0 until layout.lineCount - 1).map { layout.getLineEnd(it) }
            assertTrue("$caption breaks at $breaks", breaks.all { caption[it - 1] == ' ' || caption.getOrNull(it) == ' ' })
        }
    }

    @Test
    fun signedOutTheProfileOffersSignIn() {
        show(fixtures.me(ProfileContent.SignedOut))
        compose.onNodeWithText("Sign in with MyAnimeList to see your profile here").assertExists()
        compose.onNodeWithText("Sign in").performClick()
        compose.onNodeWithText("Open another profile").performClick()
        assertEquals(listOf(ProfileEvent.SignIn, ProfileEvent.StartOpenProfile()), events)
    }

    @Test
    fun aPrivateListAndAnUnknownNameSayWhatTheyAreAndOfferAnotherName() {
        val cases =
            listOf(
                Triple(fixtures.privateName, DataError.PrivateList, "This list is private"),
                Triple(fixtures.unknownName, DataError.UnknownUser, "MyAnimeList has no user with this name"),
            )
        var state by mutableStateOf(fixtures.of(fixtures.privateName, ProfileContent.Failed(DataError.PrivateList)))
        compose.setContent {
            KirokuTheme(
                dark = false,
                dynamicColor = false,
            ) { ProfileScreen(state, { events += it }, SnackbarHostState()) }
        }
        for ((name, error, message) in cases) {
            state = fixtures.of(name, ProfileContent.Failed(error))
            compose.onNodeWithText(message).assertExists()
            compose.onNodeWithText("Retry").assertDoesNotExist()
            compose.onNodeWithText("Open another profile").performClick()
        }
        // The dialog starts empty after a private list and from the name that was not found.
        assertEquals(listOf(ProfileEvent.StartOpenProfile(), ProfileEvent.StartOpenProfile(fixtures.unknownName)), events)
    }

    @Test
    fun aFailedLoadOffersRetry() {
        show(fixtures.of(fixtures.otherName, ProfileContent.Failed(DataError.NoConnection)))
        compose.onNodeWithText("No connection").assertExists()
        compose.onNodeWithText("Retry").performClick()
        assertEquals(listOf(ProfileEvent.Retry), events)
    }

    @Test
    fun aLongListLoadsWithItsProgressLine() {
        show(fixtures.reading(fixtures.otherName, 3_000, 12_400))
        val line = "Loading 3,000\u00A0of\u00A012,400"
        compose.onNodeWithText(line).assertExists()
        assertEquals(1, compose.onAllNodes(hasText(line) or hasContentDescription(line)).fetchSemanticsNodes().size)
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h640dp-xhdpi", fontScale = 2f)
    fun bothProgressLinesWrapAfterTheVerbWithLargeText() {
        val lines = listOf(fixtures.reading(fixtures.otherName, 3_000, 12_400), fixtures.reading(fixtures.otherName, 1_200, null))
        var state by mutableStateOf(lines[0])
        compose.setContent { KirokuTheme(dark = false, dynamicColor = false) { ProfileScreen(state, {}, SnackbarHostState()) } }
        val verb = "Загружено "
        for (line in lines) {
            state = line
            val results = mutableListOf<TextLayoutResult>()
            compose
                .onNodeWithText(verb, substring = true, useUnmergedTree = true)
                .fetchSemanticsNode()
                .config[SemanticsActions.GetTextLayoutResult]
                .action!!
                .invoke(results)
            val layout = results.single()
            // Centred text is narrower than its paragraph, so every line is checked against the width it may take.
            val width = layout.layoutInput.constraints.maxWidth
            val inside = (0 until layout.lineCount).all { layout.getLineLeft(it) >= 0f && layout.getLineRight(it) <= width }
            assertTrue("${layout.layoutInput.text} runs past its width", inside)
            val breaks = (0 until layout.lineCount - 1).map { layout.getLineEnd(it) }
            assertTrue("${layout.layoutInput.text} breaks at $breaks", breaks.all { it == verb.length })
        }
    }

    @Test
    fun theDialogOpensOnlyANameAndEachRecentName() {
        show(fixtures.me().copy(openProfile = OpenProfile(" ", fixtures.recent)))
        compose.onNodeWithText("Open").assertIsNotEnabled()
        compose.onNodeWithText(fixtures.recent[2]).performClick()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(listOf(ProfileEvent.OpenProfile(fixtures.recent[2]), ProfileEvent.DismissOpenProfile), events)
    }

    @Test
    @OptIn(ExperimentalRoborazziApi::class, InternalRoborazziApi::class)
    fun theDialogKeepsItsWindowAndFocusAsImeInsetsChange() {
        show(fixtures.me().copy(openProfile = OpenProfile(fixtures.otherName, listOf("sample_viewer"))))
        val field = compose.onNodeWithTag(ProfileTags.nameField)
        val cancel = compose.onNodeWithText("Cancel")
        val decor = fetchRobolectricWindowRoots().last().decorView
        val startBottom = cancel.fetchSemanticsNode().boundsInWindow.bottom
        val screenHeight = compose.activity.window.decorView.height
        val selection = TextRange(0, fixtures.otherName.length)

        var previousBottom = startBottom
        for (height in listOf(0, 180, 360, 540)) {
            compose.runOnIdle {
                assertEquals(WindowManager.LayoutParams.MATCH_PARENT, decor.layoutParams.height)
                assertEquals(screenHeight, decor.height)
                decor.applyImeInsets(height)
            }
            val bottom =
                cancel
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .boundsInWindow.bottom
            assertTrue("Footer bottom $bottom, previous $previousBottom, IME height $height", bottom <= previousBottom)
            assertTrue("Footer bottom $bottom, IME top ${screenHeight - height}", bottom <= screenHeight - height)
            previousBottom = bottom
            assertEquals(selection, field.assertIsFocused().fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        }
        assertTrue(previousBottom < startBottom)
        field.performImeAction()
        assertEquals(listOf(ProfileEvent.OpenProfile(fixtures.otherName)), events)
    }

    @Test
    @Config(qualifiers = "en-w411dp-h480dp-xhdpi")
    @OptIn(ExperimentalRoborazziApi::class, InternalRoborazziApi::class)
    fun aMediumWindowWithATallImeKeepsTheFieldAndActionsReachable() {
        show(fixtures.me().copy(openProfile = OpenProfile(fixtures.otherName, fixtures.recent)))
        val decor = fetchRobolectricWindowRoots().last().decorView
        val field = compose.onNodeWithTag(ProfileTags.nameField)
        val fieldId = field.assertIsFocused().fetchSemanticsNode().id
        val selection = TextRange(1, 4)
        field.performSemanticsAction(SemanticsActions.SetSelection) { it(selection.start, selection.end, false) }
        events.clear()
        val density = compose.activity.resources.displayMetrics.density
        val status = (24 * density).toInt()
        val imeHeight = (300 * density).toInt()
        for (height in listOf(imeHeight / 2, imeHeight)) {
            compose.runOnIdle { decor.applyImeInsets(height, status) }
            assertSame(decor, fetchRobolectricWindowRoots().last().decorView)
            assertEquals(WindowManager.LayoutParams.MATCH_PARENT, decor.layoutParams.height)
            val node = field.assertIsFocused().fetchSemanticsNode()
            assertEquals(fieldId, node.id)
            assertEquals(selection, node.config[SemanticsProperties.TextSelectionRange])
        }

        val safeBottom = decor.height - imeHeight
        for (control in listOf(field, compose.onNodeWithText("Cancel"), compose.onNodeWithText("Open"), field)) {
            val node = control.performScrollTo().assertIsDisplayed().fetchSemanticsNode()
            assertEquals(node.size.height.toFloat(), node.boundsInWindow.height, 1f)
            assertTrue(node.boundsInWindow.top >= status)
            assertTrue(node.boundsInWindow.bottom <= safeBottom)
        }
        val focused = field.assertIsFocused().fetchSemanticsNode()
        assertEquals(fieldId, focused.id)
        assertEquals(selection, focused.config[SemanticsProperties.TextSelectionRange])
        field.performImeAction()
        assertEquals(listOf(ProfileEvent.OpenProfile(fixtures.otherName)), events)
    }

    private fun View.applyImeInsets(
        height: Int,
        status: Int = 0,
    ) {
        val ime = WindowInsets.Type.ime()
        val builder =
            WindowInsets
                .Builder(checkNotNull(rootWindowInsets))
                .setInsets(ime, Insets.of(0, 0, 0, height))
                .setVisible(ime, height != 0)
        if (status > 0) {
            val bars = WindowInsets.Type.statusBars()
            builder.setInsets(bars, Insets.of(0, status, 0, 0)).setVisible(bars, true)
        }
        dispatchApplyWindowInsets(builder.build())
    }

    @Test
    fun touchingTheBackdropDismissesTheDialog() {
        show(fixtures.me().copy(openProfile = OpenProfile("", emptyList())))
        compose.onNode(isDialog()).performTouchInput { click(Offset(4f, 4f)) }
        assertEquals(listOf(ProfileEvent.DismissOpenProfile), events)
    }

    @Test
    @Config(qualifiers = "en-w891dp-h411dp-xhdpi")
    fun inAShortWindowTheWholeDialogScrolls() {
        show(fixtures.me().copy(openProfile = OpenProfile("", fixtures.recent)))
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("Cancel")) and hasAnyDescendant(hasText("User name"))).assertExists()
    }

    @Test
    fun theDialogOpensTheNameInAPastedProfileLink() {
        show(fixtures.me().copy(openProfile = OpenProfile("https://myanimelist.net/profile/${fixtures.otherName}?view=all", emptyList())))
        compose.onNodeWithText("Open").performClick()
        assertEquals(listOf(ProfileEvent.OpenProfile(fixtures.otherName)), events)
    }

    @Test
    fun aLinkThatIsNotAProfileStaysInTheFieldAndSaysWhatTheFieldTakes() {
        var text by mutableStateOf("https://anilist.co/user/${fixtures.otherName}/")
        compose.setContent {
            KirokuTheme(dark = false, dynamicColor = false) {
                ProfileScreen(fixtures.me().copy(openProfile = OpenProfile(text, emptyList())), { events += it }, SnackbarHostState())
            }
        }
        for (refused in listOf("myanimelist.net/animelist/${fixtures.otherName}", "a b", text)) {
            compose.onNodeWithText(REFUSED, useUnmergedTree = true).assertExists()
            compose.onNodeWithText("Open").assertIsNotEnabled()
            text = refused
            compose.waitForIdle()
        }
    }

    @Test
    fun aNameTheAppTakesSaysNothing() {
        show(fixtures.me().copy(openProfile = OpenProfile(fixtures.otherName, emptyList())))
        compose.onNodeWithText(REFUSED, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Open").performClick()
        assertEquals(listOf(ProfileEvent.OpenProfile(fixtures.otherName)), events)
    }

    @Test
    fun theDialogOpensTheTypedName() {
        show(fixtures.me().copy(openProfile = OpenProfile(" ${fixtures.otherName} ", emptyList())))
        compose.onNodeWithText("Recent").assertDoesNotExist()
        compose.onNodeWithText("Open").assertIsEnabled().performClick()
        assertEquals(listOf(ProfileEvent.OpenProfile(fixtures.otherName)), events)
    }

    // 57 / 8 is 7.125 exactly, which rounding half to even would show as 7.12.
    @Test
    fun theMeanAndTheDaysRoundHalfUpAsMalDoes() {
        val scores = listOf(8, 8, 8, 8, 8, 7, 5, 5)
        val entries =
            Fixtures.reference.entries
                .take(scores.size)
                .zip(scores) { entry, score -> entry.copy(values = entry.values.copy(score = score)) }
        show(fixtures.me(ProfileContent.Shown(fixtures.set.user, statisticsOf(entries))))
        compose.onNodeWithText("7.13").assertExists()
        assertEquals(7.12, roundedHalfUp(7.115, 2), 0.0)
        assertEquals(0.3, roundedHalfUp(0.25, 1), 0.0)
    }

    private companion object {
        const val REFUSED = "Enter up to\u00A064\u00A0characters (Latin letters, digits, _\u00A0and\u00A0-) or a MyAnimeList profile link"
    }
}
