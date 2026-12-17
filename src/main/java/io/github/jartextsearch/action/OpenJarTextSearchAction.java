package io.github.jartextsearch.action;

import com.intellij.ide.actions.searcheverywhere.SearchEverywhereManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import io.github.jartextsearch.search.JarTextSearchEverywhereContributor;
import org.jetbrains.annotations.NotNull;

public class OpenJarTextSearchAction extends AnAction implements DumbAware {

    @Override
    public void actionPerformed(@NotNull AnActionEvent e) {
        Project project = e.getProject();
        if (project == null) {
            return;
        }
        SearchEverywhereManager manager = SearchEverywhereManager.getInstance(project);
        manager.show(JarTextSearchEverywhereContributor.ID, "", e);
    }
}
