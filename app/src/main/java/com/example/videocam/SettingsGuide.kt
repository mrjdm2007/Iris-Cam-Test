package com.example.videocam

import android.app.Activity
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Searchable plain-language explanations of the Iris Cam features that are not obvious (basics are left out on purpose). */
object SettingsGuide {
    private data class Entry(val section: String, val title: String, val detail: String)

    private val entries = listOf(
        Entry("Looks", "LUT button (left of the screen)", "One tap switches ALL looks on or off, in photo and in video. It remembers your last look, so tapping again brings it back. In video, press and hold the button to hide or show the look only on the screen while recording: the recorded video still has the look."),
        Entry("Looks", "What is a LUT / Looks & LUT?", "A LUT is a ready-made colour recipe, like a film-style filter that is applied to every pixel. Pick one in LOOKS. Intensity decides how strong it is: 0% is the original picture, 100% is the full look."),
        Entry("Looks", "Auto LUT strength", "In video, the look strength follows the scene by itself (weaker outdoors, a little stronger indoors) so colours do not look over-cooked in bright sun. Turn it off in TOOLS to keep the exact strength you set with the slider."),
        Entry("Looks", "Import .cube LUT", "Lets you load a free .cube colour file from your phone and use it as a look for both photos and video. It appears as \"Imported .cube\" in the Cinema LUT group."),
        Entry("Looks", "Vintage film looks and Film grain", "The four vintage looks (Faded Rose, Teal Cross-Process, Sea Mist, Lavender Haze) copy old film prints: faded colours, grain and, in video, flicker, dust and scratches. After you pick one, the LOOKS panel shows a FILM GRAIN slider: lower it for a cleaner picture, 0% keeps the film colours but removes the grain. While a vintage look is on, video defaults to 1080p and a 720p resolution becomes available (it is not offered for other looks); 720p keeps these heavy textures smooth on warm phones."),
        Entry("Looks", "VHS Tape look", "Makes pictures and video look like an old VHS tape: smeared colour with red and blue edges, scanlines, tape noise, a torn band that rolls up the screen, noisy bottom edge and small white dropout dashes. Find it in LOOKS under Cinematic. In video the tape effects move live; in photos they are fixed."),
        Entry("Looks", "Infrared looks", "Imitate infrared photography. False Colour turns leaves pink and the sky cyan. Black and White turns leaves bright white and the sky dark. They are colour effects made from a normal camera, not a real infrared sensor."),
        Entry("Looks", "RAW Monochrome (photo)", "A black-and-white photo built directly from the sensor's raw brightness, before any colour processing. It looks cleaner and more detailed than turning a colour photo grey. It only works in photo mode on phones that can shoot RAW, and takes a little longer to save."),
        Entry("Looks", "RGB trim per lens", "The RED / GREEN / BLUE sliders at the bottom of the LOOKS panel nudge the colour of the lens you are using. 100% is neutral. Each lens remembers its own values, which helps match the colour of different lenses."),
        Entry("Looks", "Flat profile", "A low-contrast, low-colour picture meant for colour grading later. Built-in looks know how to undo it, so they still look right. Do not use it if you want to share the video straight away."),
        Entry("Portrait", "Portrait video", "Blurs the background of your video, like a portrait photo. It starts only when a face is seen and fades in and out over 2 seconds. Smart blur follows the focus slider: none when the subject is far, more when close. The blur is in the recording, not on the live screen. Above 6% blur the edge around the person (hair, shoulders) is refined automatically."),
        Entry("Portrait", "Smart blur vs Manual blur", "Smart changes the blur for you using distance, lens and number of faces (none with more than 2 faces). Manual keeps the exact amount you choose."),
        Entry("Portrait", "Portrait photo mode", "In photo mode a green prompt appears when one or two faces are found. Tap it to blur the background. It stays confirmed for five minutes, switches off when the face leaves and comes back if the face returns."),
        Entry("Portrait", "Bokeh enhancement", "Makes the blurred background of portrait photos look like a real lens: round soft highlights with adjustable strength, glow and shape. It only affects the background, not the face."),
        Entry("Portrait", "Background colour shift", "Changes the colour or saturation of only the background while the person stays natural, for example a black-and-white background with a colour subject."),
        Entry("Portrait", "1.4x button", "One-tap portrait setup: 1.4x zoom with portrait blur ready. Good for faces at a natural distance. Turn the button off in TOOLS."),
        Entry("Focus", "Smart focus pull", "Moves focus smoothly from one subject to another during video. Face to Face: between two faces. Subject to Landscape: from a close subject to the far scene. Detect automatically: the app decides. Set how long the pull takes under Focus pull time."),
        Entry("Focus", "Eye autofocus", "Finds the eye of a person or animal and keeps focus on it. A green box follows the eye. It is paused in settings panels to save power."),
        Entry("Focus", "Focus peaking", "Paints red on the sharpest edges so you can see what is in focus when focusing by hand. Low, Medium and High change how strict it is. It is only on screen and never saved."),
        Entry("Focus", "Autofocus Smooth / Fast", "Smooth refocuses gently, which looks better in video. Fast jumps quickly to the new subject, better for photos and action."),
        Entry("Exposure", "Gentle exposure shift", "In video, brightness changes slowly and smoothly instead of jumping when you move from dark to bright. You must pick your mains frequency (50 Hz in India and Europe, 60 Hz in the Americas) so the smooth change does not flicker under lights."),
        Entry("Exposure", "Anti-banding", "Removes dark bands that roll through the picture under indoor lights. Pick 50 Hz or 60 Hz to match your country's electricity. Auto works for most phones."),
        Entry("Exposure", "Highlight-weighted metering", "The camera lowers exposure when too much of the picture is pure white, so bright skies and lamps keep their detail."),
        Entry("Exposure", "Histogram and False colour", "The histogram is a graph of brightness: bars piled on the right mean overexposed, on the left mean too dark. False colour paints brightness levels in colours (purple and blue: very dark, green: middle grey, pink: typical skin brightness, yellow: close to burning out, red: burnt white). They are for checking only and are not saved."),
        Entry("Photo quality", "Photo formats (RAW, Ultra HDR, HDR bracket)", "RAW develop: the app builds the photo from raw sensor data for natural detail. Ultra HDR: a photo that glows brighter on HDR screens. Multi-frame HDR: several different exposures merged so bright and dark parts keep detail. Files are bigger and saving takes longer."),
        Entry("Photo quality", "Night and Astro scene", "Night takes a 1 second exposure for dark scenes; keep the phone still. Astro adds several long exposures together over about 5 minutes for stars; it needs a tripod."),
        Entry("Photo quality", "Fast moving objects", "Uses a very short exposure to freeze motion such as pets and sports. Pictures get darker and a bit noisier, so use it in good light."),
        Entry("Photo quality", "Edge enhancement", "Sharpening done by the camera. Off is softer and more natural, Standard is the phone's normal look, High is crisper but can show halos around edges."),
        Entry("Photo quality", "Sensor output", "Turns off the app's own colour, looks and contrast and shows the camera's plainest picture. Portrait and bokeh can still work. You can also choose to switch off stabilization and noise reduction."),
        Entry("Photo quality", "Chromatic aberration correction", "Removes colour fringes (purple or green edges) around bright objects. Leave it on unless it causes problems."),
        Entry("Photo quality", "Upscale 8 MP to 12.6 MP", "Makes standard photos larger by smart enlarging. It does not add real detail, it only gives a bigger file."),
        Entry("Video", "Preview quality", "Sets how sharp the live screen is while shooting. It does not change the saved photo or video. Lower is lighter on battery and heat. Photo and video have their own setting."),
        Entry("Video", "2x method", "Chooses how the 2x shortcut zooms: the camera's own zoom ratio (usually better) or cropping the picture (try it if 2x looks odd on your phone)."),
        Entry("Video", "Rack A/B and Dolly zoom box", "Rack stores two positions (A and B) for zoom, focus or exposure and moves between them smoothly in the time you set. The Dolly zoom box runs a zoom A to B move on the video screen for the famous background-stretching shot."),
        Entry("Lights", "Screen Light", "Turns your phone screen into a plain light with adjustable warmth and brightness. The camera is off while it is open. Useful as a small lamp or for lighting a subject."),
        Entry("Lights", "Lighting conditions", "Lighting conditions provide artificial light simulations for shooting at night or in a dark room. Your phone screen shows moving coloured light such as candlelight, a campfire, a passing car, thunder or neon signs, and that light falls on the subject in front of the screen. Place the phone near the subject, facing them, and film with another camera."),
        Entry("Tools", "Laptop monitor", "Shows what the camera sees on a laptop or tablet browser over Wi-Fi. Put both on the same network, then open the address and PIN shown on the phone. It also has the lighting conditions page."),
        Entry("Tools", "Performance (cores)", "Chooses how many processor cores heavy work such as photo processing may use. Auto is best. Fewer cores keeps the phone cooler but slower."),
        Entry("Tools", "Top-left status line", "Shows processor use, an estimate of graphics use, memory in MB and temperature. The graphics figure is an estimate. The temperature turns warning-coloured when the phone is getting hot; let it cool if you see that."),
        Entry("Tools", "Edit layout", "Lets you drag and resize buttons and panels to suit your hand. Portrait and landscape layouts are saved separately, and Reset brings back the original positions."),
        Entry("Tools", "Phone capabilities", "Lists what your phone's cameras really support, such as RAW, 4K 60 and the lenses it exposes. If a feature is missing in the app, check here first.")
    )

    fun show(activity: Activity) {
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
        }
        val search = EditText(activity).apply {
            hint = "Search settings and features"
            isSingleLine = true
        }
        content.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(results) }
        content.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (440 * activity.resources.displayMetrics.density).toInt()))
        fun render(query: String) {
            results.removeAllViews()
            val q = query.trim().lowercase()
            val matches = entries.filter { q.isEmpty() || it.title.lowercase().contains(q) || it.section.lowercase().contains(q) || it.detail.lowercase().contains(q) }
            if (matches.isEmpty()) {
                results.addView(TextView(activity).apply { text = "No matches. Try another setting name or related term."; setTextColor(Color.LTGRAY); setPadding(pad, pad, pad, pad) })
            }
            var section = ""
            matches.forEach { entry ->
                if (entry.section != section) {
                    section = entry.section
                    results.addView(TextView(activity).apply {
                        text = section.uppercase()
                        setTextColor(0xFFD0BCFF.toInt())
                        textSize = 11f
                        setPadding(pad / 2, pad, pad / 2, pad / 4)
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    })
                }
                results.addView(TextView(activity).apply {
                    text = entry.title + "  ›"
                    setTextColor(Color.WHITE)
                    textSize = 14f
                    setPadding(pad, pad * 3 / 4, pad, pad * 3 / 4)
                    setBackgroundColor(0xFF29272E.toInt())
                    setOnClickListener {
                        MaterialAlertDialogBuilder(activity).setTitle(entry.title).setMessage(entry.detail).setPositiveButton("Close", null).show()
                    }
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, pad / 8, 0, pad / 8) })
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { render(s?.toString() ?: "") }
            override fun afterTextChanged(s: Editable?) {}
        })
        render("")
        MaterialAlertDialogBuilder(activity).setTitle("IRIS CAM · SETTINGS GUIDE").setView(content).setPositiveButton("Done", null).show()
    }
}
