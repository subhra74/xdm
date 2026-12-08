package xdm.app.utils

import com.formdev.flatlaf.util.UIScale
import xdm.app.AppContext
import xdm.app.OS
import xdm.app.ui.screens.AppWindow
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.GridBagConstraints
import java.awt.Image
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.Area
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BaseMultiResolutionImage
import java.awt.image.BufferedImage
import java.io.IOException
import javax.imageio.ImageIO
import javax.swing.ImageIcon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.border.Border
import javax.swing.border.CompoundBorder
import javax.swing.border.EmptyBorder
import javax.swing.table.TableCellRenderer
import kotlin.math.max

private val logoSizes = intArrayOf(16, 24, 32, 48, 64, 128, 256, 512)

private fun loadImage(path: String): BufferedImage =
    AppContext::class.java.getResourceAsStream(path).use {
        ImageIO.read(it ?: throw IOException("Missing resource $path"))
    }

/** Scales [src] to [w]x[h] with bicubic filtering (steps down by halves to avoid aliasing). */
fun scaleImage(src: BufferedImage, w: Int, h: Int): BufferedImage {
    var img = src
    do {
        val nw = max(w, img.width / 2)
        val nh = max(h, img.height / 2)
        val step = BufferedImage(nw, nh, BufferedImage.TYPE_INT_ARGB)
        val g = step.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(img, 0, 0, nw, nh, null)
        g.dispose()
        img = step
    } while (img.width != w || img.height != h)
    return img
}

/** The app logo at exactly [size] px, scaled from the nearest larger bundled PNG. */
fun logoImage(size: Int): BufferedImage {
    val best = logoSizes.firstOrNull { it >= size } ?: logoSizes.last()
    val img = loadImage("/images/xdm-logo-$best.png")
    return if (best == size) img else scaleImage(img, size, size)
}

/**
 * The bundled logo keeps macOS-style padding (the artwork fills ~80% of the canvas), which looks
 * small among Windows icons, drawn edge to edge. This is the 512 px logo cropped to a square around
 * its artwork; Windows icons are scaled from it.
 */
private val croppedLogo: BufferedImage by lazy {
    val src = logoImage(512)
    var minX = src.width
    var minY = src.height
    var maxX = -1
    var maxY = -1
    for (y in 0 until src.height) {
        for (x in 0 until src.width) {
            if ((src.getRGB(x, y) ushr 24) > 16) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
    }
    if (maxX < 0) return@lazy src
    val side = max(maxX - minX, maxY - minY) + 1
    val left = ((minX + maxX + 1 - side) / 2).coerceIn(0, src.width - side)
    val top = ((minY + maxY + 1 - side) / 2).coerceIn(0, src.height - side)
    BufferedImage(side, side, BufferedImage.TYPE_INT_ARGB).also { out ->
        out.createGraphics().apply { drawImage(src.getSubimage(left, top, side, side), 0, 0, null); dispose() }
    }
}

/**
 * The logo at [size] px for Windows: edge to edge, like other Windows icons. The 16 px PNG is
 * drawn by hand and already fills its canvas, so it is used as is.
 */
fun windowsLogoImage(size: Int): BufferedImage =
    if (size <= 16) logoImage(16) else scaleImage(croppedLogo, size, size)

/**
 * Icons for a top-level window's title bar and taskbar button. On Windows, edge-to-edge versions at
 * the sizes it asks for (16 title bar, 24/32 taskbar, 48 Alt+Tab, plus their 125-200% scales);
 * elsewhere the logo as is.
 */
val windowIconImages: List<Image> by lazy {
    if (detectOS() == OS.Windows) listOf(16, 20, 24, 32, 40, 48, 64, 256).map { windowsLogoImage(it) }
    else listOf(logoImage(256))
}

/** A [size]px logo icon that stays sharp on HiDPI screens (1x, 1.5x, 2x variants). */
fun logoIcon(size: Int): ImageIcon {
    val variants = listOf(1.0, 1.5, 2.0).map { logoImage((size * it).toInt()) }
    return ImageIcon(BaseMultiResolutionImage(*variants.toTypedArray()))
}

/**
 * The monochrome tray glyph (black on transparent) at [size] px: a rounded box with a down arrow. Same
 * shapes as the Linux tray icon, packaging/icons/xdm-tray-symbolic.svg: change both. That one is on a
 * 16-unit grid with the box from 2 to 14; here the box takes [box] of the image, centred, and the arrow
 * scales with it. The frame is [frame] px wide and sits on whole pixels, so it stays a sharp line at any
 * size (2 px is 1 pt on a Retina menu bar).
 */
fun trayGlyphImage(size: Int, frame: Int, box: Double = 0.75): BufferedImage {
    val inset = Math.round(size * (1 - box) / 2).toDouble().coerceAtLeast(1.0)
    val side = size - 2 * inset
    // One unit of the SVG's grid, where the box is 12 units wide.
    val unit = side / 12
    val radius = 2.5 * unit
    val innerRadius = (radius - frame).coerceAtLeast(0.0)
    val glyph = Area(RoundRectangle2D.Double(inset, inset, side, side, 2 * radius, 2 * radius)).apply {
        subtract(Area(RoundRectangle2D.Double(
            inset + frame, inset + frame, side - 2 * frame, side - 2 * frame, 2 * innerRadius, 2 * innerRadius
        )))
        // The SVG's arrow, moved so its box corner (2, 2) lands on (inset, inset).
        val toImage = AffineTransform().apply {
            translate(inset - 2 * unit, inset - 2 * unit)
            scale(unit, unit)
        }
        add(Area(Path2D.Double().apply {
            moveTo(6.5, 5.0); lineTo(9.5, 5.0); lineTo(9.5, 7.25); lineTo(11.75, 7.25)
            lineTo(8.0, 11.0); lineTo(4.25, 7.25); lineTo(6.5, 7.25); closePath()
        }).createTransformedArea(toImage))
    }
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
    g.color = Color.BLACK
    g.fill(glyph)
    g.dispose()
    return image
}

/** Gives every component the preferred size of the widest and tallest one among them. */
fun sameWidth(vararg components: Component) {
    if (components.isEmpty()) return
    val maxW = components.maxOf { it.preferredSize.width }
    val maxH = components.maxOf { it.preferredSize.height }
    val dim = Dimension(maxW, maxH)
    components.forEach { it.preferredSize = dim }
}

/**
 * Shows [menu] under [target]: its right edge on the button's (menus of buttons at the right), or with
 * [alignStart] its left edge on the button's (a button at the left, like + New).
 */
fun showMenu(target: Component, menu: JPopupMenu, alignStart: Boolean = false) {
    menu.pack()
    val menuWidth = menu.preferredSize.width
    val targetWidth = target.preferredSize.width
    val x = if (alignStart) 0 else targetWidth - menuWidth
    menu.invoker = target
    menu.show(target, x, target.height)
}

fun gbAdd(
    comp: JComponent,
    container: Container,
    gridX: Int = 0,
    gridY: Int = 0,
    alignment: Int = GridBagConstraints.WEST,
    padding: Insets = Insets(0, 0, 0, 0),
    colSpan: Int = 1,
    rowSpan: Int = 1,
    weightX: Double = 0.0,
    horizontalFill: Boolean = false,
    verticalFill: Boolean = false,
) {
    val gc = GridBagConstraints().apply {
        anchor = alignment
        insets = padding
        gridx = gridX
        gridy = gridY
        gridheight = rowSpan
        gridwidth = colSpan
        weightx = weightX
        fill =
            if (horizontalFill) GridBagConstraints.HORIZONTAL else if (verticalFill) GridBagConstraints.VERTICAL else GridBagConstraints.NONE
    }
    container.add(comp, gc)
}

fun fixHeight(comp: JComponent) {
    val height = comp.preferredSize.height
    comp.maximumSize = Dimension(comp.maximumSize.width, height)
    comp.minimumSize = Dimension(comp.minimumSize.width, height)
}

fun padding(comp: JComponent, padding: Int, bottomPadding: Boolean = true, topPadding: Boolean = false) {
    comp.border = ScaledEmptyBorder(
        if (topPadding) padding else 0,
        0,
        if (bottomPadding) padding else 0,
        0,
    )
}

/**
 * A dialog's height: [preferred] (pixels at 100%), but never taller than the main window, so it
 * opens no bigger than the app did, nor than the screen's usable area.
 */
fun dialogHeight(preferred: Int): Int {
    val main = Frame.getFrames().firstOrNull { it is AppWindow && it.isDisplayable }
    val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds.height
    return minOf(preferred.px, main?.height?.takeIf { it > 0 } ?: Int.MAX_VALUE, screen)
}

/**
 * Gives every column's header and cells [pad] px of room on the left and right, and aligns each header like
 * its column's cells (a right-aligned number column gets a right-aligned header) instead of centring it.
 * Header text lines up with the cell text below it: the theme's own header margins (`TableHeader.cellMargins`)
 * differ from the cells' (`Table.cellMargins`), so the header's padding makes up the difference.
 * Call once, after the table's own cell renderers are set.
 */
fun JTable.padColumns(pad: Int = 8) {
    val padding = EmptyBorder(0, pad.px, 0, pad.px)
    // The cells' own border insets, from the last cell drawn; until then the theme's cell margins.
    var cellInsets: Insets? = null
    fun ownBorder(c: JComponent): Border? = (c.border as? PaddedBorder)?.outsideBorder ?: c.border

    // Renderers set their border on every call, so the padding goes around whatever they set (never twice).
    fun padded(c: Component): Component {
        (c as? JComponent)?.let {
            val own = ownBorder(it)
            if (cellInsets == null) cellInsets = own?.getBorderInsets(it)
            it.border = PaddedBorder(own, padding)
        }
        return c
    }

    fun paddedHeader(c: Component): Component {
        (c as? JComponent)?.let {
            val own = ownBorder(it)
            val ownInsets = own?.getBorderInsets(it) ?: Insets(0, 0, 0, 0)
            val cell = cellInsets ?: UIScale.scale(UIManager.getInsets("Table.cellMargins") ?: Insets(0, 0, 0, 0))
            val left = max(0, pad.px + cell.left - ownInsets.left)
            val right = max(0, pad.px + cell.right - ownInsets.right)
            it.border = PaddedBorder(own, EmptyBorder(0, left, 0, right))
        }
        return c
    }

    val bases = ArrayList<TableCellRenderer>()
    val align = IntArray(columnModel.columnCount)
    for (i in 0 until columnModel.columnCount) {
        val column = columnModel.getColumn(i)
        val base = column.cellRenderer ?: getDefaultRenderer(getColumnClass(i))
        bases += base
        align[i] = (base as? JLabel)?.horizontalAlignment ?: SwingConstants.LEADING
        column.cellRenderer = TableCellRenderer { t, value, sel, focus, row, col ->
            padded(base.getTableCellRendererComponent(t, value, sel, focus, row, col))
        }
    }
    val header = tableHeader.defaultRenderer
    bases += header
    tableHeader.defaultRenderer = TableCellRenderer { t, value, sel, focus, row, col ->
        paddedHeader(header.getTableCellRendererComponent(t, value, sel, focus, row, col)).also {
            (it as? JLabel)?.horizontalAlignment = align.getOrElse(col) { SwingConstants.LEADING }
        }
    }
    // The wrappers are not Components, so a theme change would not reach the labels they wrap.
    val refresh = java.beans.PropertyChangeListener {
        cellInsets = null
        bases.forEach { b -> (b as? Component)?.let(SwingUtilities::updateComponentTreeUI) }
    }
    addPropertyChangeListener("UI", refresh)
    tableHeader.addPropertyChangeListener("UI", refresh)
}

/** Marks the padding [padColumns] adds, so it is replaced rather than stacked. */
private class PaddedBorder(outside: Border?, inside: Border) : CompoundBorder(outside, inside)
