package com.yugahashimoto.andcode.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Labelling the lines of a references search (`andcode-files-graph.py`, `reference_labels`): each file's real
 * path is found once, where every match line resolved it again, which was nearly all of a text-mode
 * `files_find_references` on a large project.
 */
class FilesReferenceLabelsScriptTest : FilesScriptProject() {
    @Test
    fun `a file is resolved once, whatever the number of its lines that match`() {
        write("src/demo/Many.kt", "package demo", "", "fun one() = render(1)", "fun two() = render(2)", "fun three() = render(3)")
        val asked =
            python(
                "import json",
                "from pathlib import Path",
                "base = Path('.').resolve()",
                "shown = ['src/demo/Main.kt', 'src/demo/Many.kt']",
                "matches = [(path, number, 'render()', False) for path in shown for number in (1, 2, 3, 4)]",
                "count = []",
                "real = m._canonical",
                "m._canonical = lambda path: (count.append(str(path)), real(path))[1]",
                "labels = m.MODULES['andcode_files_graph'].reference_labels('render', (), base, matches)",
                "m._canonical = real",
                "wanted = sorted(str(Path(base, path)) for path in shown)",
                "print(json.dumps([len(count), sorted(set(count)) == wanted, labels is not None]))",
            )
        // Once for each of the two files, and the labels still come back.
        assertEquals("[2, true, true]", asked)
    }
}
