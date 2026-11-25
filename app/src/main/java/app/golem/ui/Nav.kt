package app.golem.ui

import app.golem.core.RemoteFile

/** Navigation callbacks handed to every screen. */
class Nav(
    val back: () -> Unit,
    val shot: (Int) -> Unit,
    /** Previous/next: swap the current shot page instead of stacking. */
    val replaceShot: (Int) -> Unit,
    val module: (shot: Int, id: String) -> Unit,
    val folder: (path: String) -> Unit,
    /** Interactive plot of one or more CSV files (paths below shotdir/). */
    val plot: (paths: List<String>) -> Unit,
    /** Interactive plot of a series from Conductor's record (see EvidenceSeries). */
    val series: (shot: Int, module: String, series: String) -> Unit,
    val live: () -> Unit,
    val sshSettings: () -> Unit,
    /** Opens a file with the best in-app viewer, or the browser. */
    val file: (RemoteFile) -> Unit,
)
