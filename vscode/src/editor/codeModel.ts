// The code questions the daemon asks (`editor.previewCallCount`, `editor.declaredProps`, `editor.spreadsProps`),
// answered with the TypeScript compiler API as the JetBrains plugin answers them with PSI (PsiCodeModel). No
// `vscode` here: the extension gives the text of open documents through SourceText.
import * as fs from 'fs';
import * as path from 'path';
import * as ts from 'typescript';
import { tagAtLine } from '../style/styleWriter';

/** A file's text and version: the editor's when it is open there, else the disk's. */
export interface SourceText {
  text(file: string): string | undefined;
  version(file: string): string;
}

export const diskText: SourceText = {
  text: (file) => {
    try {
      return fs.readFileSync(file, 'utf8');
    } catch {
      return undefined;
    }
  },
  version: (file) => {
    try {
      return String(fs.statSync(file).mtimeMs);
    } catch {
      return '0';
    }
  },
};

/** A prop the component declares, as `editor.declaredProps` sends it (the daemon classifies the type text). */
export interface Declared {
  name: string;
  typeText: string;
  optional: boolean;
  defaultText?: string;
}

export function parse(file: string, text: string): ts.SourceFile {
  const kind = /\.tsx$/i.test(file) ? ts.ScriptKind.TSX : /\.ts$/i.test(file) ? ts.ScriptKind.TS : ts.ScriptKind.JSX;
  return ts.createSourceFile(file, text, ts.ScriptTarget.Latest, true, kind);
}

/** The unqualified `preview(…)` calls of [file], in source order (`x.preview(` is not one). */
export function previewCalls(file: ts.SourceFile): ts.CallExpression[] {
  const calls: ts.CallExpression[] = [];
  const visit = (node: ts.Node): void => {
    if (ts.isCallExpression(node) && ts.isIdentifier(node.expression) && node.expression.text === 'preview') calls.push(node);
    node.forEachChild(visit);
  };
  visit(file);
  return calls;
}

/** Whether the file imports dockside-preview: only then do its `preview(…)` calls get a lens. */
export function importsPreview(text: string): boolean {
  return text.includes('dockside-preview');
}

/** Whether the JSX element that starts on [line] (0-based) spreads props (`{...rest}`). */
export function spreadsProps(file: ts.SourceFile, line: number): boolean {
  const tag = tagAtLine(file, line + 1);
  return !!tag && tag.attributes.properties.some(ts.isJsxSpreadAttribute);
}

const LEFT_OUT = new Set(['children', 'key', 'ref']);

/** The props the component of the `preview(…)` call nearest [line] (0-based) of [file] declares. */
export function declaredPropsIn(program: ts.Program, file: string, line: number): Declared[] {
  const source = program.getSourceFile(file);
  if (!source) return [];
  const checker = program.getTypeChecker();
  const lineOf = (node: ts.Node) => source.getLineAndCharacterOfPosition(node.getStart(source)).line;
  const call = previewCalls(source).reduce<ts.CallExpression | undefined>(
    (best, c) => (!best || Math.abs(lineOf(c) - line) < Math.abs(lineOf(best) - line) ? c : best),
    undefined,
  );
  const argument = call?.arguments[0] && skipOuter(call.arguments[0]);
  if (!argument) return [];
  let symbol: ts.Symbol | undefined;
  if (ts.isIdentifier(argument) || ts.isPropertyAccessExpression(argument)) symbol = checker.getSymbolAtLocation(argument);
  else {
    const tag = firstTag(argument);
    if (tag) symbol = checker.getSymbolAtLocation(tagName(target(tag)));
  }
  const fn = symbol && functionOf(symbol, checker, 0);
  const parameter = fn?.parameters[0];
  if (!parameter) return [];
  const type = checker.getTypeAtLocation(parameter);
  const defaults = defaultsOf(parameter);
  return checker.getPropertiesOfType(type).filter((p) => !LEFT_OUT.has(p.name)).map((p) => ({
    name: p.name,
    typeText: checker.typeToString(checker.getTypeOfSymbolAtLocation(p, parameter), undefined, ts.TypeFormatFlags.NoTruncation),
    optional: (p.flags & ts.SymbolFlags.Optional) !== 0,
    ...(defaults.has(p.name) ? { defaultText: defaults.get(p.name) } : {}),
  }));
}

function skipOuter(node: ts.Expression): ts.Expression {
  let e = node;
  while (ts.isParenthesizedExpression(e) || ts.isAsExpression(e) || ts.isSatisfiesExpression(e) || ts.isNonNullExpression(e)) e = e.expression;
  return e;
}

type JsxTag = ts.JsxElement | ts.JsxSelfClosingElement;

function firstTag(node: ts.Node): JsxTag | undefined {
  if (ts.isJsxElement(node) || ts.isJsxSelfClosingElement(node)) return node;
  return node.forEachChild(firstTag);
}

function tagName(tag: JsxTag): ts.JsxTagNameExpression {
  return ts.isJsxElement(tag) ? tag.openingElement.tagName : tag.tagName;
}

/**
 * The tag the props form edits: [tag], or the one its wrappers wrap (one child tag, no text, and no attribute
 * the form could edit), as dockside-preview picks it at run time (PsiCodeModel.target).
 */
export function target(tag: JsxTag): JsxTag {
  let current = tag;
  for (let i = 0; i < 10; i++) {
    if (!ts.isJsxElement(current)) return current;
    const children = current.children.filter((c): c is JsxTag => ts.isJsxElement(c) || ts.isJsxSelfClosingElement(c));
    const text = current.children.some((c) => ts.isJsxText(c) && c.text.trim() !== '');
    if (children.length !== 1 || text) return current;
    const editable = current.openingElement.attributes.properties.some((a) => {
      if (!ts.isJsxAttribute(a)) return false;
      const value = a.initializer;
      if (!value || ts.isStringLiteral(value)) return true; // `flag` alone is true; "text"
      return ts.isJsxExpression(value) && (!value.expression || isLiteral(value.expression));
    });
    if (editable) return current;
    current = children[0];
  }
  return current;
}

function isLiteral(e: ts.Expression): boolean {
  return ts.isNumericLiteral(e) || ts.isStringLiteral(e) || ts.isNoSubstitutionTemplateLiteral(e)
    || e.kind === ts.SyntaxKind.TrueKeyword || e.kind === ts.SyntaxKind.FalseKeyword || e.kind === ts.SyntaxKind.NullKeyword
    || (ts.isPrefixUnaryExpression(e) && ts.isNumericLiteral(e.operand));
}

type FunctionLike = ts.FunctionDeclaration | ts.FunctionExpression | ts.ArrowFunction | ts.MethodDeclaration;

/** The component's function, through imports, `const X = (…) => …`, re-exports and memo / forwardRef. */
function functionOf(start: ts.Symbol, checker: ts.TypeChecker, depth: number): FunctionLike | undefined {
  if (depth > 6) return undefined;
  const symbol = start.flags & ts.SymbolFlags.Alias ? checker.getAliasedSymbol(start) : start;
  const fromExpression = (expression: ts.Expression): FunctionLike | undefined => {
    const e = skipOuter(expression);
    if (ts.isArrowFunction(e) || ts.isFunctionExpression(e)) return e;
    if (ts.isCallExpression(e)) return e.arguments[0] ? fromExpression(e.arguments[0]) : undefined;
    if (ts.isIdentifier(e) || ts.isPropertyAccessExpression(e)) {
      const next = checker.getSymbolAtLocation(e);
      return next && next !== symbol ? functionOf(next, checker, depth + 1) : undefined;
    }
    return undefined;
  };
  for (const d of symbol.declarations ?? []) {
    if (ts.isFunctionDeclaration(d) || ts.isFunctionExpression(d) || ts.isArrowFunction(d) || ts.isMethodDeclaration(d)) return d;
    if (ts.isVariableDeclaration(d) && d.initializer) return fromExpression(d.initializer);
    if (ts.isExportAssignment(d)) return fromExpression(d.expression);
  }
  return undefined;
}

/** The defaults of a destructured props parameter (`{ flag = false, size = 'md' }`), as source text. */
function defaultsOf(parameter: ts.ParameterDeclaration): Map<string, string> {
  const out = new Map<string, string>();
  if (!ts.isObjectBindingPattern(parameter.name)) return out;
  for (const element of parameter.name.elements) {
    const name = element.propertyName ?? element.name;
    if (element.initializer && (ts.isIdentifier(name) || ts.isStringLiteral(name))) out.set(name.text, element.initializer.getText());
  }
  return out;
}

/**
 * A language service per tsconfig (or jsconfig), built the first time a file under it is asked about, so the
 * type checker reuses what it read; files the editor has open are read from there.
 */
export class CodeModel {
  private readonly projects = new Map<string, { service: ts.LanguageService; files: Set<string> }>();

  /** [libDirs]: where to find TypeScript's `lib.*.d.ts` (the project's TypeScript, then VS Code's). */
  constructor(private readonly source: SourceText = diskText, private readonly libDirs: (dir: string) => string[] = () => []) {}

  previewCallCount(file: string): number | undefined {
    const text = this.source.text(file);
    return text === undefined ? undefined : previewCalls(parse(file, text)).length;
  }

  spreadsProps(file: string, line: number): boolean {
    const text = this.source.text(file);
    return text !== undefined && spreadsProps(parse(file, text), line);
  }

  declaredProps(file: string, line: number): Declared[] {
    const project = this.projectFor(file);
    project.files.add(file);
    const program = project.service.getProgram();
    return program ? declaredPropsIn(program, file, line) : [];
  }

  dispose(): void {
    for (const p of this.projects.values()) p.service.dispose();
    this.projects.clear();
  }

  private projectFor(file: string) {
    const config = ts.findConfigFile(path.dirname(file), ts.sys.fileExists, 'tsconfig.json') ?? ts.findConfigFile(path.dirname(file), ts.sys.fileExists, 'jsconfig.json');
    const key = config ?? path.dirname(file);
    let project = this.projects.get(key);
    if (project) return project;
    const dir = config ? path.dirname(config) : path.dirname(file);
    let options: ts.CompilerOptions = { allowJs: true, jsx: ts.JsxEmit.Preserve };
    if (config) {
      const read = ts.readConfigFile(config, ts.sys.readFile);
      options = { ...ts.parseJsonConfigFileContent(read.config ?? {}, ts.sys, dir).options, allowJs: true };
    }
    // The bundled compiler has no lib files of its own: without one, only the declared types are known.
    const lib = this.libDirs(dir).find((d) => fs.existsSync(path.join(d, ts.getDefaultLibFileName(options))));
    options = { ...options, noEmit: true, skipLibCheck: true, ...(lib ? {} : { noLib: true }) };
    const files = new Set<string>();
    const host: ts.LanguageServiceHost = {
      getCompilationSettings: () => options,
      getScriptFileNames: () => [...files],
      getScriptVersion: (f) => this.source.version(f),
      getScriptSnapshot: (f) => {
        const text = this.source.text(f);
        return text === undefined ? undefined : ts.ScriptSnapshot.fromString(text);
      },
      getCurrentDirectory: () => dir,
      getDefaultLibFileName: (o) => (lib ? path.join(lib, ts.getDefaultLibFileName(o)) : ts.getDefaultLibFileName(o)),
      fileExists: ts.sys.fileExists,
      readFile: ts.sys.readFile,
      readDirectory: ts.sys.readDirectory,
      directoryExists: ts.sys.directoryExists,
      getDirectories: ts.sys.getDirectories,
      realpath: ts.sys.realpath,
    };
    project = { service: ts.createLanguageService(host, ts.createDocumentRegistry()), files };
    this.projects.set(key, project);
    return project;
  }
}

/** Where TypeScript's lib files may be: the project's own TypeScript, then the one VS Code ships with. */
export function libDirsFor(appRoot: string | undefined): (dir: string) => string[] {
  return (dir) => {
    const dirs: string[] = [];
    for (let d = dir; ; d = path.dirname(d)) {
      dirs.push(path.join(d, 'node_modules', 'typescript', 'lib'));
      if (path.dirname(d) === d) break;
    }
    if (appRoot) dirs.push(path.join(appRoot, 'extensions', 'node_modules', 'typescript', 'lib'));
    return dirs;
  };
}
