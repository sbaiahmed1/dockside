// The JSX element under a position, with the TypeScript compiler API (docs/vscode/foundations/editor-integration.md):
// the VS Code counterpart of the plugin's `PsiTreeUtil.getParentOfType(element, XmlTag)` in EditorCursorFollower.
import ts from 'typescript';

export interface JsxTag {
  /** As written: `View`, `Animated.View`. */
  tagName: string;
  /** Of the tag's `<`, 0-based. */
  line: number;
  column: number;
}

/** One parsed file per path, kept while its text is the same. */
const parsed = new Map<string, { text: string; file: ts.SourceFile }>();

export function sourceFile(path: string, text: string): ts.SourceFile {
  const cached = parsed.get(path);
  if (cached?.text === text) return cached.file;
  const kind = /\.ts$/i.test(path) ? ts.ScriptKind.TS : /\.tsx$/i.test(path) ? ts.ScriptKind.TSX : ts.ScriptKind.JSX;
  const file = ts.createSourceFile(path, text, ts.ScriptTarget.Latest, true, kind);
  if (parsed.size > 20) parsed.delete(parsed.keys().next().value!);
  parsed.set(path, { text, file });
  return file;
}

/** The innermost JSX element (its tag, attributes or children) containing [offset], or undefined. Fragments are skipped. */
export function jsxTagAt(path: string, text: string, offset: number): JsxTag | undefined {
  const file = sourceFile(path, text);
  let found: ts.JsxOpeningElement | ts.JsxSelfClosingElement | undefined;
  const visit = (node: ts.Node): void => {
    if (offset < node.getStart(file) || offset > node.getEnd()) return;
    if (ts.isJsxElement(node)) found = node.openingElement;
    else if (ts.isJsxSelfClosingElement(node)) found = node;
    node.forEachChild(visit);
  };
  file.forEachChild(visit);
  if (!found) return undefined;
  const start = found.getStart(file);
  const { line, character } = file.getLineAndCharacterOfPosition(start);
  return { tagName: found.tagName.getText(file), line, column: character };
}
