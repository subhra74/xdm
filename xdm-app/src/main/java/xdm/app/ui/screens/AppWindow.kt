package xdm.app.ui.screens

import xdm.app.AppContext
import xdm.app.AppContext.app
import xdm.app.I8N.text
import xdm.app.ListSelectionMode
import xdm.app.OS
import xdm.app.XDM_WINDOW_TITLE
import xdm.app.ui.components.AppMenuHandler
import xdm.app.ui.components.AppTheme
import xdm.app.ui.components.AppToolBar
import xdm.app.ui.components.AutoStartPanel
import xdm.app.ui.components.FilterListPanel
import xdm.app.ui.components.ClassicListView
import xdm.app.ui.components.DownloadListView
import xdm.app.ui.components.ExtensionUpdatePanel
import xdm.app.ui.components.FilterState
import xdm.app.ui.components.MainListViewFilter
import xdm.app.ui.components.ModernListView
import xdm.app.ui.components.UpdatePanel
import xdm.app.update.UpdateChecker
import xdm.app.utils.Browser
import xdm.app.utils.LinkDrop
import xdm.app.utils.ScaledEmptyBorder
import xdm.app.utils.WindowGeometry
import xdm.app.utils.applyMacOSWindowCustomizations
import xdm.app.utils.detectOS
import xdm.app.utils.px
import xdm.app.utils.showTrayNotification
import xdm.app.utils.windowIconImages
import xdm.core.util.Logger
import xdm.manager.DbRecord
import java.awt.*
import java.awt.event.ActionEvent
import java.awt.event.ActionListener
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.*
import javax.swing.border.MatteBorder
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

/**
 * [startHidden]: XDM started minimized (at login). The update check then waits [HIDDEN_UPDATE_CHECK_DELAY_MS],
 * or until the window is first shown, and a found update is announced with a system notification.
 */
class AppWindow(image: Image, startHidden: Boolean = false) : JFrame(), ActionListener {
    private var listView: DownloadListView = createListView(MainListViewFilter(FilterState.All, null, ""))
    private lateinit var listContainer: JPanel
    private lateinit var toolbar: AppToolBar
    private lateinit var filterPanel: FilterListPanel
    private val updatePanel = UpdatePanel()
    private val autoStartPanel = AutoStartPanel()
    /** The banners at the bottom of the window, stacked. */
    private val bannerStack = JPanel()
    /** EDT only. One "extension out of date" banner per browser, made when first needed. */
    private val extensionUpdatePanels = mutableMapOf<Browser, ExtensionUpdatePanel>()
    /** EDT only. The delayed update check of a hidden start, until it runs. */
    private var pendingUpdateCheck: Timer? = null

    init {
        title = XDM_WINDOW_TITLE
        iconImages = windowIconImages
        val os = detectOS()
        if (os == OS.Windows) {
            getRootPane().putClientProperty("JRootPane.titleBarBackground", AppTheme.sidebarBackground)
        } else if (os == OS.MacOS) {
            applyMacOSWindowCustomizations(image)
        }

        setWindowSizeAndPosition()
        initWindow()
        if (startHidden) {
            scheduleUpdateCheck()
        } else {
            checkForUpdates()
        }

        //ProgressWindow().isVisible = true
    }

    /**
     * A start at login stays off the network for a while: a process that starts with the session
     * and goes online at once is what behaviour-based antivirus heuristics look hardest at, and the
     * machine is busy logging in anyway. Showing the window cuts the wait short.
     */
    private fun scheduleUpdateCheck() {
        pendingUpdateCheck = Timer(HIDDEN_UPDATE_CHECK_DELAY_MS) { runPendingUpdateCheck() }.apply {
            isRepeats = false
            start()
        }
        addComponentListener(object : ComponentAdapter() {
            override fun componentShown(e: ComponentEvent) = runPendingUpdateCheck()
        })
    }

    private fun runPendingUpdateCheck() {
        val timer = pendingUpdateCheck ?: return
        timer.stop()
        pendingUpdateCheck = null
        checkForUpdates()
    }

    /**
     * Kicks off a background update check; if a newer release (pre-releases included) is found,
     * reveals the update banner at the bottom of the window (on the EDT), and when the window is
     * not on screen also announces it with a system notification.
     */
    private fun checkForUpdates() {
        // GitHub only supplies the latest version number; the button always opens our download page
        // (downloadUrl in app-version.json), never the GitHub release.
        UpdateChecker.checkForUpdate { info ->
            if (info != null) {
                SwingUtilities.invokeLater {
                    updatePanel.showUpdate(info.latestVersion, info.downloadUrl, info.isPreRelease)
                    if (!isVisible) {
                        notifyUpdate(info.latestVersion)
                    }
                }
            }
        }
    }

    /**
     * The banner is in a window nobody sees, so post a notification instead - once per version, or
     * every start at login would repeat it. A click brings up the window, banner included.
     */
    private fun notifyUpdate(version: String) {
        val config = AppContext.config
        if (config.notifiedUpdateVersion == version) {
            return
        }
        config.notifiedUpdateVersion = version
        config.save()
        showTrayNotification(text("UPDATE_NOTIFY_TITLE"), String.format(text("UPDATE_NOTIFY_MSG"), version))
    }

    /**
     * Shows the "extension out of date" banner for [browser], and when the window is not on screen
     * also posts a notification; a click on it brings up the window, banner included. EDT only.
     */
    fun showExtensionUpdate(browser: Browser) {
        val panel = extensionUpdatePanels.getOrPut(browser) {
            ExtensionUpdatePanel(browser).also { bannerStack.add(it) }
        }
        panel.showBanner()
        if (!isVisible) {
            showTrayNotification(
                text("EXT_UPDATE_NOTIFY_TITLE"),
                String.format(text("EXT_UPDATE_NOTIFY_MSG"), browser.displayName)
            )
        }
    }

    private fun initWindow() {
        filterPanel = FilterListPanel(
            stateChanged = { listView.filterStateChanged(it) },
            categoryChanged = { listView.filterCategoryChanged(it) }
        )
        toolbar = AppToolBar(
            { listView.searchTextChanged(it) },
            this,
            { key, asc -> listView.sort(key, asc) },
            { applyListSelectionMode() }
        )
        toolbar.setMultiSelectView(false)
        filterPanel.countsFrom { listView.records }
        wireListView()

        listContainer = JPanel(BorderLayout()).apply {
            background = AppTheme.listBackground
            add(listView.component)
        }
        val panel = JPanel(BorderLayout(10.px, 0)).apply {
            add(toolbar.component, BorderLayout.NORTH)
            add(listContainer)
            border = ScaledEmptyBorder(7, 0, 0, 0)
            background = AppTheme.listBackground
        }

        val splitPane = JSplitPane(JSplitPane.HORIZONTAL_SPLIT).apply {
            border = MatteBorder(1, 0, 0, 0, AppTheme.sidebarBorder)
            dividerLocation = 190.px
            leftComponent = filterPanel.component
            rightComponent = panel
            background = AppTheme.listBackground
        }
        add(splitPane, BorderLayout.CENTER)
        add(bannerStack.apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(autoStartPanel)
            add(updatePanel)
        }, BorderLayout.SOUTH)
        LinkDrop.install(rootPane)
        // Picks up a change made in the settings or in Task Manager while XDM was in the background.
        addWindowListener(object : WindowAdapter() {
            override fun windowActivated(e: WindowEvent) = autoStartPanel.refresh()
        })

        ToolTipManager.sharedInstance().initialDelay = 500
    }

    private fun createListView(filter: MainListViewFilter): DownloadListView =
        when (AppContext.config.listSelectionMode) {
            ListSelectionMode.CLASSIC -> ClassicListView(filter)
            ListSelectionMode.MODERN -> ModernListView(filter)
        }

    private fun wireListView() {
        listView.addRowsChangedListener { filterPanel.scheduleRecount() }
        listView.bulkSelectionCallback = { toolbar.setMultiSelectView(it) }
    }

    /**
     * After Settings is saved: swaps in the other list if the selection mode changed. The new list
     * keeps the filter and search text; the selection and scroll position start fresh.
     */
    private fun applyListSelectionMode() {
        val wanted = when (AppContext.config.listSelectionMode) {
            ListSelectionMode.CLASSIC -> ClassicListView::class
            ListSelectionMode.MODERN -> ModernListView::class
        }
        if (wanted.isInstance(listView)) return
        val old = listView.filter
        listView = createListView(MainListViewFilter(old.filterState, old.filterCategory, old.searchText))
        wireListView()
        toolbar.setMultiSelectView(false)
        listContainer.removeAll()
        listContainer.add(listView.component)
        LinkDrop.install(listView.component)
        listContainer.revalidate()
        listContainer.repaint()
        filterPanel.scheduleRecount()
    }

    fun updateDownloadInView(index: Int) {
        listView.rowUpdated(index)
    }

    fun deleteDownloadInView(index: Int) {
        listView.rowDeleted(index)
    }

    fun downloadsRemovedInView() {
        listView.rowsRemoved()
    }

    fun addDownloadInView(index: Int) {
        listView.rowAdded(index)
    }

    /** Opens Settings as the toolbar's menu does (also from the macOS Dock menu). */
    fun showSettings() = toolbar.showSettings()


    override fun actionPerformed(e: ActionEvent) {
        Logger.info("XDM", "Command: ${e.actionCommand}")
        if (e.source is JComponent) {
            val name: String = (e.source as JComponent).name ?: return

            when (name) {
                "TOOL_DOWNLOAD" -> {
                    app.addDownload(null)
                    return
                }

                "TOOL_CLEAR" -> {
                    clearDownloads()
                }
            }

            if (name.startsWith("STOP")) {
                AppMenuHandler.stopQueue(name)
            } else if (name.startsWith("START")) {
                AppMenuHandler.startQueue(name)
            } else if ("TOOL_DOWNLOAD" == name || "MENU_ADD_URL" == name) {
                app.addDownload(null)
            } else if ("PAUSE" == name || "MENU_PAUSE" == name) {
                // AppMenuHandler.pauseDownloads(this);
            } else if ("LBL_SHOW_PROGRESS" == name) {
                AppMenuHandler.showProgressWindow(this)
            } else if ("MENU_RESTART" == name) {
                listView.selectedItems.forEach { AppMenuHandler.restartDownload(it) }
            } else if ("RESUME" == name || "MENU_RESUME" == name) {
                //        AppMenuHandler.resumeDownloads(this);
            } else if ("CTX_OPEN_FILE" == name) {
                AppMenuHandler.openFile(this)
            } else if ("CTX_OPEN_FOLDER" == name) {
                //        AppMenuHandler.openFolder(this);
            } else if ("MENU_EXIT" == name) {
                // XDMApp.getInstance().exit();
            } else if ("MENU_OPTIONS" == name || "OPTIONS" == name) {
                // SettingsPage.getInstance().showPanel(this, "PG_SETTINGS");
            } else if ("MENU_REFRESH_LINK" == name) {
                AppMenuHandler.openRefreshPage(this)
            } else if ("MENU_PROPERTIES" == name) {
                //AppMenuHandler.showProperties(this)
            } else if ("MENU_BROWSER_INT" == name) {
                // SettingsPage.getInstance().showPanel(this, "BTN_MONITORING");
            } else if ("MENU_SPEED_LIMITER" == name) {
                //        int ret = SpeedLimiter.getSpeedLimit();
                //        if (ret >= 0) {
                //          Config.getInstance().setSpeedLimit(ret);
                //        }
            } else if ("DESC_Q_TITLE" == name) {
                // SettingsPage.getInstance().showPanel(this, "Q_MAN");
            } else if ("TOOL_DELETE" == name) {
                Logger.info("Selected items: ${listView.selectedItems}")
                AppMenuHandler.deleteSelectedDownloads(listView.selectedItems, this)
            } else if ("MENU_DELETE_COMPLETED" == name) {
                AppMenuHandler.deleteCompleted(this)
            } else if ("MENU_ABOUT" == name) {
                //				AboutPage aboutPage = new AboutPage(this);
                //				aboutPage.showPanel();
            } else if ("CTX_SAVE_AS" == name) {
                AppMenuHandler.changeFile(this)
            } else if ("MENU_IMPORT" == name) {
                //        JFileChooser jfc = new JFileChooser();
                //        if (jfc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
                //          File file = jfc.getSelectedFile();
                //          XDMApp.getInstance().loadDownloadList(file);
                //        }
            } else if ("MENU_EXPORT" == name) {
                //        JFileChooser jfc = new JFileChooser();
                //        if (jfc.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
                //          File file = jfc.getSelectedFile();
                //          XDMApp.getInstance().saveDownloadList(file);
                //        }
            } else if ("MENU_CONTENTS" == name) {
                //        XDMUtils.browseURL(XDMApp.APP_WIKI_URL);
            } else if ("MENU_HOME_PAGE" == name) {
                //        XDMUtils.browseURL(XDMApp.APP_HOME_URL);
            } else if ("MENU_UPDATE" == name) {
                //        XDMUtils.browseURL(XDMApp.APP_UPDATE_CHK_URL + XDMApp.APP_VERSION);
            } else if ("MENU_LANG" == name) {
                AppMenuHandler.showLanguageDlg(this)
            } else if ("MENU_BATCH_DOWNLOAD" == name) {
                AppMenuHandler.showBatchDialog(this)
            } else if ("LBL_OPTIMIZE_NETWORK" == name) {
                AppMenuHandler.optimizeRWin()
            } else if ("LBL_TRANSLATE" == name) {
                AppMenuHandler.openTranslationPage()
            } else if ("LBL_SUPPORT_PAGE" == name) {
                AppMenuHandler.openSupportPage()
            } else if ("LBL_REPORT_PROBLEM" == name) {
                AppMenuHandler.openBugReportPage()
            }
        }
    }

    private fun clearDownloads() {
        listView.clear()
    }

    private fun createMainMenu() {
        val bar = JMenuBar()

        val file = JMenu(text("MENU_FILE"))

        addMenuItem("MENU_ADD_URL", file)
        addMenuItem("MENU_VIDEO_DWN", file)
        addMenuItem("MENU_BATCH_DOWNLOAD", file)
        addMenuItem("MENU_DELETE_DWN", file)
        addMenuItem("MENU_DELETE_COMPLETED", file)
        addMenuItem("MENU_EXPORT", file)
        addMenuItem("MENU_IMPORT", file)
        addMenuItem("MENU_EXIT", file)

        val dwn = JMenu(text("MENU_DOWNLOAD"))

        addMenuItem("MENU_PAUSE", dwn)
        addMenuItem("MENU_RESUME", dwn)
        addMenuItem("MENU_RESTART", dwn)
        addMenuItem("DESC_Q_TITLE", dwn)

        val popupListener: PopupMenuListener =
            object : PopupMenuListener {
                override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) {
//                    loadQueueMenu(startQMenu!!)
//                    loadQueueMenu(stopQMenu!!)
                }

                override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {}

                override fun popupMenuCanceled(e: PopupMenuEvent) {}
            }

//        startQMenu = addSubMenu("MENU_START_Q", dwn, popupListener)
//        stopQMenu = addSubMenu("MENU_STOP_Q", dwn, popupListener)

        val tools = JMenu(text("MENU_TOOLS"))

        addMenuItem("MENU_OPTIONS", tools)
        addMenuItem("MENU_REFRESH_LINK", tools)
        addMenuItem("MENU_PROPERTIES", tools)
        addMenuItem("MENU_SPEED_LIMITER", tools)
        addMenuItem("MENU_LANG", tools)
        addMenuItem("MENU_MEDIA_CONVERTER", tools)
        addMenuItem("LBL_OPTIMIZE_NETWORK", tools)
        addMenuItem("MENU_BROWSER_INT", tools)

        val help = JMenu(text("MENU_HELP"))
        addMenuItem("MENU_CONTENTS", help)
        addMenuItem("MENU_HOME_PAGE", help)
        addMenuItem("LBL_SUPPORT_PAGE", help)
        addMenuItem("LBL_REPORT_PROBLEM", help)
        addMenuItem("LBL_TRANSLATE", help)
        addMenuItem("MENU_UPDATE", help)
        addMenuItem("MENU_ABOUT", help)

        bar.add(file)
        bar.add(dwn)
        bar.add(tools)
        bar.add(help)

        jMenuBar = bar
    }

    private fun addMenuItem(id: String, menu: JComponent) {
        val mItem = JMenuItem(text(id))
        mItem.name = id
        mItem.addActionListener(this)
        menu.add(mItem)
    }

    private fun addSubMenu(id: String, parentMenu: JMenu, popupListener: PopupMenuListener): JMenu {
        val menu = JMenu(text(id))
        menu.name = id
        menu.addActionListener(this)
        menu.popupMenu.addPopupMenuListener(popupListener)
        parentMenu.add(menu)
        return menu
    }

    /** Back where the user left it (monitor, position, size, maximized), else 800x500 centered. */
    private fun setWindowSizeAndPosition() {
        WindowGeometry.restore(this, "main", 800, 500)
    }

    private fun loadQueueMenu(menu: JMenu) {
        if (menu.name == "MENU_START_Q") {
            loadStartQueueMenu(menu)
        } else if (menu.name == "MENU_STOP_Q") {
            loadStopQueueMenu(menu)
        }
    }

    private fun loadStopQueueMenu(menu: JMenu) {
        //    menu.removeAll();
        //    ArrayList<DownloadQueue> queues = XDMApp.getInstance().getQueueList();
        //    for (int i = 0; i < queues.size(); i++) {
        //      DownloadQueue q = queues.get(i);
        //      if (q.isRunning()) {
        //        JMenuItem mitem = new JMenuItem(q.getName());
        //        mitem.setForeground(ColorResource.getLightFontColor());
        //        mitem.setName("STOP:" + q.getQueueId());
        //        mitem.addActionListener(this);
        //        menu.add(mitem);
        //      }
        //    }
    }

    private fun loadStartQueueMenu(menu: JMenu) {
        //    menu.removeAll();
        //    ArrayList<DownloadQueue> queues = XDMApp.getInstance().getQueueList();
        //    for (int i = 0; i < queues.size(); i++) {
        //      DownloadQueue q = queues.get(i);
        //      if (!q.isRunning()) {
        //        JMenuItem mitem = new JMenuItem(q.getName());
        //        mitem.setForeground(ColorResource.getLightFontColor());
        //        mitem.setName("START:" + q.getQueueId());
        //        mitem.addActionListener(this);
        //        menu.add(mitem);
        //      }
        //    }
    }

    private fun createPopupMenu() {
//        popupCtx = JPopupMenu()
//        addMenuItem("CTX_OPEN_FILE", popupCtx!!)
//        addMenuItem("CTX_OPEN_FOLDER", popupCtx!!)
//        addMenuItem("CTX_SAVE_AS", popupCtx!!)
//        addMenuItem("MENU_PAUSE", popupCtx!!)
//        addMenuItem("MENU_RESUME", popupCtx!!)
//        addMenuItem("MENU_DELETE_DWN", popupCtx!!)
//        addMenuItem("MENU_REFRESH_LINK", popupCtx!!)
//        addMenuItem("LBL_SHOW_PROGRESS", popupCtx!!)
//        addMenuItem("CTX_COPY_URL", popupCtx!!)
//        addMenuItem("CTX_COPY_FILE", popupCtx!!)
//        addMenuItem("MENU_PROPERTIES", popupCtx!!)
        //    popupCtx.setInvoker(listView.getComponent());
        //    listView.installPopupMenu(popupCtx, this);
    }

    val selectedDownloads: List<DbRecord>
        get() = emptyList() // listView.getSelectedItems();

}

/** How long a start at login waits before its update check. */
private const val HIDDEN_UPDATE_CHECK_DELAY_MS = 5 * 60 * 1000
