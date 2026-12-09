// Write to Code for the Styles tab: the style changes made on the device, written into the JSX that creates the element
// (an inline style object, a StyleSheet.create entry, the last object of a style array, or a new style). The TS
// compiler API port of the plugin's StyleCodeWriter (PSI); the same decisions and the same text.
import ts from 'typescript';

export interface TextEdit {
  path: string;
  /** Offsets in that file's text. */
  start: number;
  end: number;
  text: string;
}

export interface StylePlan {
  edits: TextEdit[];
  /** What was edited: `inline style`, `StyleSheet entry styles.card`, `style array`, `new style`. */
  what: string;
}

/** Reads another file of the project for an imported style sheet: its path and text, or undefined. */
export type ReadModule = (fromPath: string, specifier: string) => { path: string; text: string } | undefined;

/** A style value as JS source: numbers and booleans as they are, other text quoted (StyleService.jsValue). */
export function jsValue(text: string): string {
  const t = text.trim();
  if (/^-?\d+(\.\d+)?$/.test(t) || t === 'true' || t === 'false' || t === 'null') return t;
  if (t.startsWith('[') || t.startsWith('{')) return t;
  if (t.startsWith("'") || t.startsWith('"')) return t;
  return "'" + t.replace(/\\/g, '\\\\').replace(/'/g, "\\'") + "'";
}

/** A device override (a JSON value) as the text jsValue reads: strings as they are, the rest as JSON. */
export function overrideText(value: unknown): string {
  return typeof value === 'string' ? value : JSON.stringify(value);
}

function parse(path: string, text: string): ts.SourceFile {
  const kind = /\.tsx$/i.test(path) ? ts.ScriptKind.TSX : /\.ts$/i.test(path) ? ts.ScriptKind.TS : /\.jsx$/i.test(path) ? ts.ScriptKind.JSX : ts.ScriptKind.JSX;
  return ts.createSourceFile(path, text, ts.ScriptTarget.Latest, true, kind);
}

type Tag = ts.JsxOpeningElement | ts.JsxSelfClosingElement;

/** The JSX element whose `<` is on [line] (1-based), the first one on the line (AuditIssueAnnotator.tagAt). */
export function tagAtLine(file: ts.SourceFile, line: number): Tag | undefined {
  const starts = file.getLineStarts();
  if (line < 1 || line > starts.length) return undefined;
  const from = starts[line - 1];
  const to = line < starts.length ? starts[line] : file.text.length;
  let found: Tag | undefined;
  const visit = (node: ts.Node): void => {
    if (found || node.getEnd() < from || node.getStart(file) >= to) return;
    if (ts.isJsxElement(node) || ts.isJsxSelfClosingElement(node)) {
      const start = node.getStart(file);
      if (start >= from && start < to) {
        found = ts.isJsxElement(node) ? node.openingElement : node;
        return;
      }
    }
    node.forEachChild(visit);
  };
  file.forEachChild(visit);
  return found;
}

function unwrap(e: ts.Expression): ts.Expression {
  let x = e;
  while (ts.isParenthesizedExpression(x) || ts.isAsExpression(x) || ts.isSatisfiesExpression(x) || ts.isNonNullExpression(x)) x = x.expression;
  return x;
}

function propertyName(p: ts.ObjectLiteralElementLike, file: ts.SourceFile): string | undefined {
  if (!p.name) return undefined;
  if (ts.isIdentifier(p.name) || ts.isStringLiteral(p.name) || ts.isNumericLiteral(p.name)) return p.name.text;
  return p.name.getText(file);
}

function findProperty(literal: ts.ObjectLiteralExpression, name: string, file: ts.SourceFile) {
  return literal.properties.find((p) => propertyName(p, file) === name);
}

/** `name` declared in [file] as `const name = X.create({ … })` (or any call with an object argument): that object. */
function sheetIn(file: ts.SourceFile, name: string): ts.ObjectLiteralExpression | undefined {
  let found: ts.ObjectLiteralExpression | undefined;
  const visit = (node: ts.Node): void => {
    if (found) return;
    if (ts.isVariableDeclaration(node) && ts.isIdentifier(node.name) && node.name.text === name && node.initializer) {
      const init = unwrap(node.initializer);
      if (ts.isCallExpression(init)) {
        const arg = init.arguments[0] && unwrap(init.arguments[0]);
        if (arg && ts.isObjectLiteralExpression(arg)) found = arg;
      }
      return;
    }
    node.forEachChild(visit);
  };
  file.forEachChild(visit);
  return found;
}

/** Where [name] comes from when [file] imports it: the module and the name it is exported under. */
function importOf(file: ts.SourceFile, name: string): { specifier: string; exported: string } | undefined {
  for (const s of file.statements) {
    if (!ts.isImportDeclaration(s) || !ts.isStringLiteral(s.moduleSpecifier)) continue;
    const named = s.importClause?.namedBindings;
    if (named && ts.isNamedImports(named)) {
      for (const el of named.elements) {
        if (el.name.text === name) return { specifier: s.moduleSpecifier.text, exported: (el.propertyName ?? el.name).text };
      }
    }
  }
  return undefined;
}

/** `styles.card` → the `card` object of `const styles = StyleSheet.create({ card: { … } })`, here or in an imported file. */
function styleSheetEntry(ref: ts.PropertyAccessExpression, file: ts.SourceFile, readModule?: ReadModule): { literal: ts.ObjectLiteralExpression; file: ts.SourceFile } | undefined {
  const qualifier = unwrap(ref.expression);
  if (!ts.isIdentifier(qualifier)) return undefined;
  let sheetFile = file;
  let sheet = sheetIn(file, qualifier.text);
  if (!sheet && readModule) {
    const from = importOf(file, qualifier.text);
    const module = from && readModule(file.fileName, from.specifier);
    if (from && module) {
      sheetFile = parse(module.path, module.text);
      sheet = sheetIn(sheetFile, from.exported);
    }
  }
  if (!sheet) return undefined;
  const entry = findProperty(sheet, ref.name.text, sheetFile);
  const value = entry && ts.isPropertyAssignment(entry) ? unwrap(entry.initializer) : undefined;
  return value && ts.isObjectLiteralExpression(value) ? { literal: value, file: sheetFile } : undefined;
}

/** Replaces, removes (with its comma) and adds properties of [literal]. */
function setProperties(literal: ts.ObjectLiteralExpression, file: ts.SourceFile, changes: Record<string, string | null>): TextEdit[] {
  const text = file.text;
  const edits: TextEdit[] = [];
  const missing: string[] = [];
  for (const [prop, value] of Object.entries(changes)) {
    const property = findProperty(literal, prop, file);
    if (property && value !== null) {
      if (ts.isPropertyAssignment(property)) {
        edits.push({ path: file.fileName, start: property.initializer.getStart(file), end: property.initializer.getEnd(), text: value });
      } else {
        // A shorthand `{ padding }`: becomes `padding: value`.
        edits.push({ path: file.fileName, start: property.getStart(file), end: property.getEnd(), text: `${prop}: ${value}` });
      }
    } else if (property) {
      let end = property.getEnd();
      while (end < text.length && /\s/.test(text[end])) end++;
      if (end < text.length && text[end] === ',') end++;
      edits.push({ path: file.fileName, start: property.getStart(file), end, text: '' });
    } else if (value !== null) {
      missing.push(`${prop}: ${value}`);
    }
  }
  if (missing.length) {
    const last = literal.properties[literal.properties.length - 1];
    if (last) edits.push({ path: file.fileName, start: last.getEnd(), end: last.getEnd(), text: ', ' + missing.join(', ') });
    else {
      const at = literal.getEnd() - 1;
      edits.push({ path: file.fileName, start: at, end: at, text: ' ' + missing.join(', ') + ' ' });
    }
  }
  return edits;
}

/**
 * The edits that write [changes] (property → JS source, null to remove) into the JSX starting on [line] (1-based)
 * of [path], or undefined when the element's style cannot be found in the code.
 */
export function planStyleEdit(path: string, text: string, line: number, changes: Record<string, string | null>, readModule?: ReadModule): StylePlan | undefined {
  const file = parse(path, text);
  const tag = tagAtLine(file, line);
  if (!tag) return undefined;
  const attribute = tag.attributes.properties.find((a): a is ts.JsxAttribute => ts.isJsxAttribute(a) && a.name.getText(file) === 'style');
  const init = attribute?.initializer;
  const expression = init && ts.isJsxExpression(init) && init.expression ? unwrap(init.expression) : undefined;

  let target: { literal: ts.ObjectLiteralExpression; file: ts.SourceFile } | undefined;
  if (expression && ts.isObjectLiteralExpression(expression)) target = { literal: expression, file };
  else if (expression && ts.isArrayLiteralExpression(expression)) {
    const last = expression.elements[expression.elements.length - 1];
    const lastObject = last && unwrap(last as ts.Expression);
    if (lastObject && ts.isObjectLiteralExpression(lastObject)) target = { literal: lastObject, file };
  } else if (expression && ts.isPropertyAccessExpression(expression)) target = styleSheetEntry(expression, file, readModule);

  if (target) {
    return {
      edits: setProperties(target.literal, target.file, changes),
      what: expression && ts.isPropertyAccessExpression(expression) ? `StyleSheet entry ${expression.getText(file)}` : 'inline style',
    };
  }
  const additions = Object.entries(changes).filter((e): e is [string, string] => e[1] !== null);
  if (!additions.length) return undefined;
  const literal = '{ ' + additions.map(([k, v]) => `${k}: ${v}`).join(', ') + ' }';
  if (!attribute) {
    const at = tag.tagName.getEnd();
    return { edits: [{ path, start: at, end: at, text: ` style={${literal}}` }], what: 'new style' };
  }
  if (expression && ts.isArrayLiteralExpression(expression)) {
    const at = expression.getEnd() - 1;
    return { edits: [{ path, start: at, end: at, text: expression.elements.length ? `, ${literal}` : literal }], what: 'style array' };
  }
  if (expression) {
    return { edits: [{ path, start: expression.getStart(file), end: expression.getEnd(), text: `[${expression.getText(file)}, ${literal}]` }], what: 'style array' };
  }
  return undefined;
}
