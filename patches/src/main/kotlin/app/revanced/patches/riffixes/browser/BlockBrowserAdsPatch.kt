package app.revanced.patches.riffixes.browser

import app.revanced.patcher.extensions.ExternalLabel
import app.revanced.patcher.extensions.InstructionExtensions.addInstructions
import app.revanced.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.revanced.patcher.extensions.InstructionExtensions.instructions
import app.revanced.patcher.patch.PatchException
import app.revanced.patcher.patch.bytecodePatch
import app.revanced.com.android.tools.smali.dexlib2.mutable.MutableMethod.Companion.toMutable
import app.revanced.patches.riffixes.shared.EXTENSION
import app.revanced.patches.riffixes.shared.EXTENSION_PACKAGE
import app.revanced.patches.riffixes.shared.RIF_COMPATIBILITY
import app.revanced.patches.riffixes.shared.STRING
import app.revanced.patches.riffixes.shared.method
import app.revanced.patches.riffixes.shared.rifSymbols
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter

private const val ADBLOCK = "$EXTENSION_PACKAGE/Adblock;"
private const val CONTEXT = "Landroid/content/Context;"
private const val MENU = "Landroid/view/Menu;"
private const val WEB_VIEW = "Landroid/webkit/WebView;"
private const val REQUEST = "Landroid/webkit/WebResourceRequest;"
private const val RESPONSE = "Landroid/webkit/WebResourceResponse;"

@Suppress("unused")
val blockBrowserAdsPatch = bytecodePatch(
    name = "Block ads in browser",
    description = "Blocks ads and trackers in rif's built-in browser and hides the gaps they leave, using uBlock " +
        "Origin's filter lists and scripts. Turn it off or on with \"Block ads\" in the browser's menu.",
) {
    compatibleWith(*RIF_COMPATIBILITY)
    extendWith(EXTENSION)

    execute {
        val symbols = rifSymbols()
        val browser = symbols.browser
        val client = "${browser.removeSuffix(";")}\$j;"

        // The browser's WebViewClient doesn't filter requests, so give it a shouldInterceptRequest.
        val pageStarted = method(client, "onPageStarted", listOf(WEB_VIEW, STRING, "Landroid/graphics/Bitmap;"), "V")
        val clientClass = proxy(classes.first { it.type == client }).mutableClass
        if (clientClass.methods.any { it.name == "shouldInterceptRequest" }) {
            throw PatchException("$client already has a shouldInterceptRequest")
        }
        clientClass.methods.add(
            ImmutableMethod(
                client,
                "shouldInterceptRequest",
                listOf(WEB_VIEW, REQUEST).map { ImmutableMethodParameter(it, emptySet<Annotation>(), null) },
                RESPONSE,
                AccessFlags.PUBLIC.value,
                null,
                null,
                ImmutableMethodImplementation(3, emptyList(), null, null),
            ).toMutable().apply {
                addInstructions(
                    0,
                    """
                        invoke-static { p1, p2 }, $ADBLOCK->intercept($WEB_VIEW$REQUEST)$RESPONSE
                        move-result-object p1
                        return-object p1
                    """,
                )
            },
        )
        pageStarted.addInstructions(
            0,
            "invoke-static { p1, p2 }, $ADBLOCK->pageStarted($WEB_VIEW$STRING)V",
        )
        method(client, "onPageCommitVisible", listOf(WEB_VIEW, STRING), "V")
            .addInstructions(0, "invoke-static { p1 }, $ADBLOCK->pageVisible($WEB_VIEW)V")

        // Every browser view, as soon as it exists: what's set up here applies from its first page on.
        val constructor = method(symbols.browserWebView.substringAfter(":"), "<init>", listOf(CONTEXT), "V")
        constructor.addInstructions(
            constructor.instructions.indexOfLast { it.opcode == Opcode.RETURN_VOID },
            "invoke-static { p0 }, $ADBLOCK->attach($WEB_VIEW)V",
        )

        // One menu serves every screen: hide the item on each refresh, then show it if the browser is open.
        method("Lcom/andrewshu/android/reddit/MainActivity;", "onPrepareOptionsMenu", listOf(MENU), "Z")
            .addInstructions(0, "invoke-static { p1 }, $ADBLOCK->hideMenuItem($MENU)V")

        // The menu refresh of all of rif's link viewers; only the browser is a [browser].
        // Its WebView field is private to it.
        val webView = proxy(classes.first { it.type == browser }).mutableClass.fields
            .firstOrNull { "${it.name}:${it.type}" == symbols.browserWebView }
            ?: throw PatchException("$browser->${symbols.browserWebView} not found")
        webView.accessFlags = webView.accessFlags and AccessFlags.PRIVATE.value.inv() or AccessFlags.PUBLIC.value

        val prepareMenu = method(symbols.linkViewer, symbols.prepareViewerMenu, listOf(MENU), "V")
        prepareMenu.addInstructionsWithLabels(
            0,
            """
                instance-of v0, p0, $browser
                if-eqz v0, :not_browser
                move-object v0, p0
                check-cast v0, $browser
                iget-object v0, v0, $browser->${symbols.browserWebView}
                invoke-static { p1, v0 }, $ADBLOCK->showMenuItem($MENU$WEB_VIEW)V
            """,
            ExternalLabel("not_browser", prepareMenu.instructions.first()),
        )
    }
}
