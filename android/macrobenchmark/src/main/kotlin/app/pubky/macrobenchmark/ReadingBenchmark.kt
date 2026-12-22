package app.pubky.macrobenchmark

import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.MemoryUsageMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/**
 * How long the app takes to show Home, how evenly Home and the longest articles scroll, and the memory in use afterwards. It measures the
 * `benchmark` build, whose posts and pictures are made up inside the app: no request leaves the device. Each measurement first
 * does once, unmeasured, what it measures, so that every iteration finds the same posts and pictures on disk.
 */
@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class ReadingBenchmark {
    @get:Rule
    val rule = MacrobenchmarkRule()

    /** `timeToInitialDisplay` is the first frame, `timeToFullDisplay` the first with posts. */
    @Test
    fun coldLaunchToFirstContent() {
        var isWarm = false
        rule.measureRepeated(
            packageName = APP,
            metrics = listOf(StartupTimingMetric()),
            iterations = 10,
            startupMode = StartupMode.COLD,
            setupBlock = {
                if (!isWarm) {
                    startHome()
                    isWarm = true
                }
                pressHome()
            },
        ) { startHome() }
    }

    @Test
    fun scrollHome() = measureReading(HOME_LIST, ANY_CARD)

    /** 50,000 characters of text. */
    @Test
    fun openAndScrollTheLongestText() = measureArticle(number = 651)

    /** 10,000 list items. */
    @Test
    fun openAndScrollTheLongestList() = measureArticle(number = 652)

    /** 2,000 pictures, of 40 files. */
    @Test
    fun openAndScrollTheMostPictures() = measureArticle(number = 653)

    /** From the tap on the article's card in Home. [number] is `SyntheticNexus.LONG_TEXT` and the two after it. */
    private fun measureArticle(number: Int) {
        val card = By.res(Pattern.compile("post\\.card\\..*:SYNTHETIC0$number"))
        measureReading(ARTICLE_LIST, ANY_BLOCK, prepare = { scrollTo(card) }) {
            // In the card's own margin, clear of links and of the author.
            val bounds = found(card).visibleBounds
            device.click(bounds.left + bounds.width() / 50, bounds.centerY())
            check(device.wait(Until.hasObject(By.res("article.block.0")), TIMEOUT)) { "article $number did not open" }
        }
    }

    /**
     * Opens [list] with [open] and flings down it, every iteration in a new process, so that the memory is that of this alone. The
     * unmeasured first time also checks that the flings moved the [rows]: ones that miss the list would measure a still screen.
     */
    private fun measureReading(
        list: String,
        rows: Pattern,
        prepare: MacrobenchmarkScope.() -> Unit = {},
        open: MacrobenchmarkScope.() -> Unit = {},
    ) {
        var isWarm = false
        fun MacrobenchmarkScope.start() {
            killProcess()
            startHome()
            prepare()
        }
        rule.measureRepeated(
            packageName = APP,
            metrics = listOf(FrameTimingMetric(), MemoryUsageMetric(MemoryUsageMetric.Mode.Last)),
            iterations = 5,
            setupBlock = {
                if (!isWarm) {
                    start()
                    open()
                    val top = firstOf(rows)
                    scroll(list)
                    check(firstOf(rows) != top) { "the flings did not move $list from $top" }
                    isWarm = true
                }
                start()
            },
        ) {
            open()
            scroll(list)
        }
    }

    private fun MacrobenchmarkScope.startHome() {
        startActivityAndWait()
        check(device.wait(Until.hasObject(By.res(ANY_CARD)), TIMEOUT)) { "Home shows no post" }
    }

    private fun MacrobenchmarkScope.scroll(list: String) {
        repeat(FLINGS) {
            found(By.res(list)).withoutSystemGestures(this).fling(Direction.DOWN)
            device.waitForIdle()
        }
    }

    /** The resource id of the topmost of the [rows] on screen. */
    private fun MacrobenchmarkScope.firstOf(rows: Pattern): String {
        found(By.res(rows))
        return checkNotNull(device.findObjects(By.res(rows)).minByOrNull { it.visibleBounds.top }) { "no $rows on screen" }.resourceName
    }

    private fun MacrobenchmarkScope.scrollTo(card: BySelector) {
        repeat(FLINGS * 2) {
            if (device.hasObject(card)) return
            found(By.res(HOME_LIST)).withoutSystemGestures(this).scroll(Direction.DOWN, 0.4f)
            device.waitForIdle()
        }
        error("not in Home's first posts: $card")
    }

    private fun MacrobenchmarkScope.found(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), TIMEOUT)) { "not on screen: $selector" }

    /** A swipe that starts at the very edge would be the system's. */
    private fun UiObject2.withoutSystemGestures(scope: MacrobenchmarkScope): UiObject2 = apply { setGestureMargin(scope.device.displayWidth / 5) }

    private companion object {
        const val APP = "app.pubky.mobile.benchmark"

        // The app's test tags (`TestTags`), which are resource ids in its accessibility tree.
        const val HOME_LIST = "home.list"
        const val ARTICLE_LIST = "postDetail.list"
        val ANY_CARD: Pattern = Pattern.compile("post\\.card\\..*")
        val ANY_BLOCK: Pattern = Pattern.compile("article\\.block\\..*")
        const val FLINGS = 5
        const val TIMEOUT = 10_000L
    }
}
