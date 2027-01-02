package dev.scpk.idea

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil
import dev.scpk.idea.git.ReusePanel
import git4idea.workingTrees.GitWorktreeConfigCopyContext
import git4idea.workingTrees.dialog.GitWorktreeSettingsPanelHandle
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import javax.swing.JCheckBox

// Keep Git classes out of the disabled-plugin test path.
internal object NativeCreation {
    fun exercise(project: Project, source: Path, target: Path) {
        lateinit var handle: GitWorktreeSettingsPanelHandle
        val form = panel { handle = ReusePanel().configure(this, project, source) }
        val option = UIUtil.findComponentOfType(form, JCheckBox::class.java)!!
        check(!option.isSelected)
        val root = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source)!!
        val context = GitWorktreeConfigCopyContext(project, root, target)
        fun apply() {
            val result = ApplicationManager.getApplication().executeOnPooledThread(java.util.concurrent.Callable {
                runBlocking { handle.apply(context) }
            })
            waitWithEventsDispatching("Apply worktree options", { result.isDone }, 20)
            result.get()
        }
        apply()
        check(!target.resolve(".scpk").toFile().exists())
        option.isSelected = true
        apply()
        check(target.resolve(".scpk/out/app@jvm/classes/A.class").toFile().isFile)
        check(!target.resolve(".scpk/intellij-linked").toFile().exists())
    }
}
