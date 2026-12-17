package io.github.jartextsearch.search;

import com.intellij.icons.AllIcons;
import com.intellij.ide.actions.searcheverywhere.FoundItemDescriptor;
import com.intellij.ide.actions.searcheverywhere.PossibleSlowContributor;
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributor;
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereContributorFactory;
import com.intellij.ide.actions.searcheverywhere.SearchEverywhereManager;
import com.intellij.ide.actions.searcheverywhere.WeightedSearchEverywhereContributor;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.ScrollType;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.IndexNotReadyException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.JarFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.ui.ColoredListCellRenderer;
import com.intellij.ui.SimpleTextAttributes;
import com.intellij.util.Processor;
import io.github.jartextsearch.index.ClassBytecodeLocator;
import io.github.jartextsearch.index.JarSearchIndexService;
import io.github.jartextsearch.index.JarSearchMatch;
import io.github.jartextsearch.settings.JarTextSearchSettings;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.util.ArrayList;
import java.util.List;

public class JarTextSearchEverywhereContributor
        implements WeightedSearchEverywhereContributor<JarSearchMatch>, PossibleSlowContributor, DumbAware {

    public static final String ID = "JarTextSearchEverywhereContributor";

    private final Project project;

    public JarTextSearchEverywhereContributor(@Nullable Project project) {
        this.project = project;
    }

    @Override
    public @NotNull String getSearchProviderId() {
        return ID;
    }

    @Override
    public @NotNull @Nls String getGroupName() {
        return "Jar Text";
    }

    @Override
    public int getSortWeight() {
        return 450;
    }

    @Override
    public boolean showInFindResults() {
        return true;
    }

    @Override
    public boolean isShownInSeparateTab() {
        return true;
    }

    @Override
    public void fetchWeightedElements(
            @NotNull String pattern,
            @NotNull ProgressIndicator progressIndicator,
            @NotNull Processor<? super FoundItemDescriptor<JarSearchMatch>> consumer
    ) {
        if (project == null || project.isDisposed()) {
            return;
        }
        if (!isJarTextTabActive(project)) {
            return;
        }
        JarSearchIndexService.getInstance(project).search(
                pattern,
                progressIndicator,
                match -> consumer.process(new FoundItemDescriptor<>(match, match.weight))
        );
    }

    /**
     * Avoid scanning dependency JARs when the user is searching in the "All" tab (Shift+Shift).
     * Only run when the dedicated "Jar Text" tab is active, or when invoked outside the popup
     * (e.g. "Open in Find Tool Window").
     */
    private static boolean isJarTextTabActive(@NotNull Project project) {
        SearchEverywhereManager manager = SearchEverywhereManager.getInstance(project);
        if (!manager.isShown()) {
            return true;
        }
        try {
            return ID.equals(manager.getSelectedTabID());
        } catch (IllegalStateException ignored) {
            return true;
        }
    }

    @Override
    public boolean processSelectedItem(@NotNull JarSearchMatch selected, int modifiers, @NotNull String searchText) {
        if (project == null || project.isDisposed()) {
            return false;
        }

        VirtualFile vf = JarFileSystem.getInstance()
                .findFileByPath(selected.jarPath + JarFileSystem.JAR_SEPARATOR + selected.entryPath);
        if (vf == null) {
            return false;
        }

        List<String> keywords = parseKeywords(searchText);
        boolean caseSensitive = JarTextSearchSettings.getInstance().caseSensitive;

        ApplicationManager.getApplication().invokeLater(() -> {
            if (project.isDisposed()) {
                return;
            }
            Editor editor = FileEditorManager.getInstance(project)
                    .openTextEditor(new OpenFileDescriptor(project, vf, 0), true);
            if (editor != null) {
                if (navigateInEditor(project, vf, editor, selected, keywords, caseSensitive)) {
                    return;
                }
            }

            if (selected.isClass && selected.methodName != null && !selected.methodName.isEmpty()
                    && !"<clinit>".equals(selected.methodName)) {
                PsiElement targetMethod = ReadAction.compute(() -> findTargetMethod(project, vf, selected.methodName));
                if (targetMethod instanceof NavigatablePsiElement && ((NavigatablePsiElement) targetMethod).canNavigate()) {
                    ((NavigatablePsiElement) targetMethod).navigate(true);
                    return;
                }
            }
            int line = Math.max(0, selected.lineNumber - 1);
            new OpenFileDescriptor(project, vf, line, 0).navigate(true);
        });
        return true;
    }

    private static List<String> parseKeywords(String searchText) {
        List<String> result = new ArrayList<>();
        if (searchText == null) {
            return result;
        }
        for (String part : searchText.split("&&")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static boolean navigateInEditor(
            Project project,
            VirtualFile vf,
            Editor editor,
            JarSearchMatch selected,
            List<String> keywords,
            boolean caseSensitive
    ) {
        String docText = editor.getDocument().getText();
        if (docText.isEmpty() || keywords.isEmpty()) {
            return false;
        }

        String primary = keywords.get(0);

        // 1. For non-class resources, prefer exact line hit first
        if (!selected.isClass && selected.lineNumber > 0) {
            int lineIdx = selected.lineNumber - 1;
            if (lineIdx < editor.getDocument().getLineCount()) {
                int lineStart = editor.getDocument().getLineStartOffset(lineIdx);
                int lineEnd = editor.getDocument().getLineEndOffset(lineIdx);
                int hit = ClassBytecodeLocator.indexOfText(docText, primary, lineStart, lineEnd, caseSensitive);
                if (hit >= 0) {
                    selectAndScroll(editor, hit, primary.length());
                    return true;
                }
            }
        }

        // 2. For class files, prefer searching inside all overloads of the bytecode-matched method
        if (selected.isClass && selected.methodName != null && !selected.methodName.isEmpty()
                && !"<clinit>".equals(selected.methodName) && !selected.methodName.startsWith("lambda$")) {
            List<TextRange> methodRanges = ReadAction.compute(() -> findMethodRanges(project, vf, selected.methodName));
            for (TextRange range : methodRanges) {
                int start = Math.max(0, range.getStartOffset());
                int end = Math.min(docText.length(), range.getEndOffset());
                int hit = ClassBytecodeLocator.indexOfText(docText, primary, start, end, caseSensitive);
                if (hit >= 0) {
                    selectAndScroll(editor, hit, primary.length());
                    return true;
                }
            }
        }

        // 3. Fallback: search entire decompiled/resource document text (covers <clinit>, lambdas, annotations, constants)
        int hit = ClassBytecodeLocator.indexOfText(docText, primary, 0, docText.length(), caseSensitive);
        if (hit >= 0) {
            selectAndScroll(editor, hit, primary.length());
            return true;
        }

        // 4. Try secondary keywords if primary was folded/transformed by decompiler
        for (int i = 1; i < keywords.size(); i++) {
            String kw = keywords.get(i);
            int subHit = ClassBytecodeLocator.indexOfText(docText, kw, 0, docText.length(), caseSensitive);
            if (subHit >= 0) {
                selectAndScroll(editor, subHit, kw.length());
                return true;
            }
        }
        return false;
    }

    private static void selectAndScroll(Editor editor, int offset, int length) {
        if (editor.isDisposed()) {
            return;
        }
        int docLen = editor.getDocument().getTextLength();
        int safeStart = Math.max(0, Math.min(offset, docLen));
        int safeEnd = Math.max(safeStart, Math.min(safeStart + length, docLen));
        editor.getCaretModel().moveToOffset(safeStart);
        editor.getSelectionModel().setSelection(safeStart, safeEnd);
        editor.getScrollingModel().scrollToCaret(ScrollType.CENTER);
    }

    private static List<TextRange> findMethodRanges(Project project, VirtualFile vf, String methodName) {
        List<TextRange> ranges = new ArrayList<>();
        try {
            PsiFile psiFile = PsiManager.getInstance(project).findFile(vf);
            if (!(psiFile instanceof PsiClassOwner)) {
                return ranges;
            }
            for (PsiClass psiClass : ((PsiClassOwner) psiFile).getClasses()) {
                PsiMethod[] methods = "<init>".equals(methodName)
                        ? psiClass.getConstructors()
                        : psiClass.findMethodsByName(methodName, false);
                for (PsiMethod m : methods) {
                    PsiElement nav = m.getNavigationElement();
                    TextRange range = (nav != null ? nav.getTextRange() : null);
                    if (range == null) {
                        range = m.getTextRange();
                    }
                    if (range != null && range.getLength() > 0) {
                        ranges.add(range);
                    }
                }
            }
        } catch (IndexNotReadyException ignored) {
            return ranges;
        }
        return ranges;
    }

    private static @Nullable PsiElement findTargetMethod(Project project, VirtualFile vf, String methodName) {
        try {
            PsiFile psiFile = PsiManager.getInstance(project).findFile(vf);
            if (!(psiFile instanceof PsiClassOwner)) {
                return null;
            }
            for (PsiClass psiClass : ((PsiClassOwner) psiFile).getClasses()) {
                if ("<init>".equals(methodName)) {
                    PsiMethod[] constructors = psiClass.getConstructors();
                    if (constructors.length > 0) {
                        return constructors[0];
                    }
                } else {
                    PsiMethod[] methods = psiClass.findMethodsByName(methodName, false);
                    if (methods.length > 0) {
                        return methods[0];
                    }
                }
            }
        } catch (IndexNotReadyException ignored) {
            return null;
        }
        return null;
    }

    @Override
    public @NotNull ListCellRenderer<? super JarSearchMatch> getElementsRenderer() {
        return new ColoredListCellRenderer<>() {
            @Override
            protected void customizeCellRenderer(
                    @NotNull JList<? extends JarSearchMatch> list,
                    JarSearchMatch value,
                    int index,
                    boolean selected,
                    boolean hasFocus
            ) {
                if (value == null) {
                    return;
                }
                setIcon(value.isClass ? AllIcons.Nodes.Class : AllIcons.FileTypes.Any_type);

                SimpleTextAttributes nameAttr = value.isPriority
                        ? SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES
                        : SimpleTextAttributes.REGULAR_ATTRIBUTES;
                append(value.displayName, nameAttr);

                if (value.isClass && value.methodName != null && !value.methodName.isEmpty()) {
                    String suffix = "." + value.methodName + "():" + value.lineNumber;
                    append(suffix, SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES);
                } else if (!value.isClass && value.lineNumber > 0) {
                    append(":" + value.lineNumber, SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES);
                }

                if (value.packageOrDir != null && !value.packageOrDir.isEmpty()) {
                    append("  of " + value.packageOrDir, SimpleTextAttributes.GRAYED_ATTRIBUTES);
                }

                append("  [" + value.jarName + "]", SimpleTextAttributes.GRAY_ITALIC_ATTRIBUTES);
            }
        };
    }

    @Override
    public @Nullable Object getDataForItem(@NotNull JarSearchMatch element, @NotNull String dataId) {
        if (CommonDataKeys.VIRTUAL_FILE.is(dataId)) {
            return JarFileSystem.getInstance()
                    .findFileByPath(element.jarPath + JarFileSystem.JAR_SEPARATOR + element.entryPath);
        }
        return null;
    }

    public static class Factory implements SearchEverywhereContributorFactory<JarSearchMatch> {
        @Override
        public @NotNull SearchEverywhereContributor<JarSearchMatch> createContributor(@NotNull AnActionEvent initEvent) {
            return new JarTextSearchEverywhereContributor(initEvent.getProject());
        }
    }
}
