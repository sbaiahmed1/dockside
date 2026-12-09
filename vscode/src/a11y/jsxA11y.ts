// What the code alone shows about accessibility, as you type, and the fixes (docs/vscode/inspect/accessibility.md):
// the port of the plugin's AccessibilityJsxInspection.problems and JsxA11y on the TypeScript AST. Pure, for the
// unit tests: A11yControl turns problems into diagnostics and fixes into code actions.
import ts from 'typescript';
import { tagAtLine } from '../style/styleWriter';

export type Tag = ts.JsxOpeningElement | ts.JsxSelfClosingElement;

export interface Edit {
  start: number;
  end: number;
  text: string;
}

export interface Fix {
  title: string;
  /** Fixes of one family are applied together by "Fix all … in this file", each with its own value. */
  family: string;
  edits: Edit[];
}

export interface Problem {
  rule: string;
  message: string;
  tag: Tag;
  /** The tag name, underlined. */
  start: number;
  end: number;
}

export const TOUCHABLES = new Set(['Pressable', 'TouchableOpacity', 'TouchableHighlight', 'TouchableWithoutFeedback', 'TouchableNativeFeedback']);

/** The names imported from 'react-native', by local name. */
export function reactNativeImports(text: string): Map<string, string> {
  const out = new Map<string, string>();
  for (const m of text.matchAll(/import\s*\{([^}]*)\}\s*from\s*['"]react-native['"]/g)) {
    for (const spec of m[1].split(',').map((s) => s.trim()).filter((s) => s && !s.startsWith('type '))) {
      const parts = spec.split(/\s+as\s+/);
      out.set(parts[parts.length - 1].trim(), parts[0].trim());
    }
  }
  return out;
}

export function parseJsx(path: string, text: string): ts.SourceFile {
  const kind = /\.tsx$/i.test(path) ? ts.ScriptKind.TSX : /\.ts$/i.test(path) ? ts.ScriptKind.TS : ts.ScriptKind.JSX;
  return ts.createSourceFile(path, text, ts.ScriptTarget.Latest, true, kind);
}

function attrName(a: ts.JsxAttribute): string {
  return ts.isIdentifier(a.name) ? a.name.text : a.name.getText();
}

export function attr(tag: Tag, ...names: string[]): ts.JsxAttribute | undefined {
  for (const name of names) {
    const found = tag.attributes.properties.find((p): p is ts.JsxAttribute => ts.isJsxAttribute(p) && attrName(p) === name);
    if (found) return found;
  }
  return undefined;
}

export function has(tag: Tag, ...names: string[]): boolean {
  return !!attr(tag, ...names);
}

/** A literal value: `"x"`, `{'x'}`, `{false}`, `{-1}` give x, x, false, -1; a bare attribute true; other expressions undefined. */
export function literal(a: ts.JsxAttribute | undefined): string | undefined {
  if (!a) return undefined;
  const init = a.initializer;
  if (!init) return 'true';
  if (ts.isStringLiteral(init)) return init.text;
  if (!ts.isJsxExpression(init) || !init.expression) return undefined;
  let e = init.expression;
  while (ts.isParenthesizedExpression(e)) e = e.expression;
  if (ts.isStringLiteral(e) || ts.isNoSubstitutionTemplateLiteral(e) || ts.isNumericLiteral(e)) return e.text;
  if (ts.isPrefixUnaryExpression(e) && e.operator === ts.SyntaxKind.MinusToken && ts.isNumericLiteral(e.operand)) return `-${e.operand.text}`;
  if (e.kind === ts.SyntaxKind.TrueKeyword) return 'true';
  if (e.kind === ts.SyntaxKind.FalseKeyword) return 'false';
  if (e.kind === ts.SyntaxKind.NullKeyword) return 'null';
  return undefined;
}

/** An attribute's value as written: `"header"` or `{false}`. */
function raw(a: ts.JsxAttribute | undefined): string | undefined {
  return a?.initializer?.getText();
}

/** The element's children (empty for a self-closing tag). */
function children(tag: Tag): readonly ts.JsxChild[] {
  return ts.isJsxOpeningElement(tag) && ts.isJsxElement(tag.parent) ? tag.parent.children : [];
}

/** The JSX tags inside the element, at any depth. */
function descendants(tag: Tag): Tag[] {
  const out: Tag[] = [];
  const visit = (node: ts.Node): void => {
    if (ts.isJsxSelfClosingElement(node)) out.push(node);
    else if (ts.isJsxElement(node)) out.push(node.openingElement);
    node.forEachChild(visit);
  };
  for (const c of children(tag)) visit(c);
  return out;
}

/** Whether the element has text (or an expression that may render text) between its tags, at any depth. */
export function hasContentText(tag: Tag): boolean {
  const visit = (node: ts.Node): boolean => {
    if (ts.isJsxText(node)) return node.text.trim() !== '';
    if (ts.isJsxExpression(node)) return !!node.expression;
    if (ts.isJsxElement(node)) return node.children.some(visit);
    if (ts.isJsxFragment(node)) return node.children.some(visit);
    return false;
  };
  return children(tag).some(visit);
}

/** "share-alt" or "icons/share_alt.png" as a label: "Share alt". */
export function humanize(name: string): string {
  let base = name.slice(name.lastIndexOf('/') + 1);
  base = base.split('@')[0];
  if (base.includes('.')) base = base.slice(0, base.lastIndexOf('.'));
  if (!base) base = name;
  const words = base.replace(/([a-z])([A-Z])/g, '$1 $2').replace(/[-_.]+/g, ' ').trim().toLowerCase();
  return words.charAt(0).toUpperCase() + words.slice(1);
}

/** Labels for common icon names: what the button does, not what the icon shows. */
const ICON_LABELS: [string[], string][] = [
  [['trash', 'delete', 'bin', 'remove'], 'Delete'],
  [['close', 'x', 'xmark', 'times', 'dismiss', 'clear'], 'Close'],
  [['menu', 'hamburger', 'bars', 'navicon'], 'Menu'],
  [['search', 'magnify', 'magnifyingglass', 'find'], 'Search'],
  [['explore', 'compass', 'discover'], 'Explore'],
  [['settings', 'cog', 'gear', 'gearshape', 'sliders', 'tune'], 'Settings'],
  [['share', 'upload-square'], 'Share'],
  [['heart', 'like', 'favorite', 'favourite'], 'Favourite'],
  [['star'], 'Add to favourites'],
  [['add', 'plus', 'create-new'], 'Add'],
  [['edit', 'pencil', 'create', 'pen', 'square-and-pencil'], 'Edit'],
  [['back', 'arrow-back', 'chevron-back', 'chevron-left', 'arrow-left'], 'Back'],
  [['forward', 'next', 'chevron-forward', 'chevron-right', 'arrow-forward', 'arrow-right'], 'Next'],
  [['home', 'house'], 'Home'],
  [['person', 'user', 'account', 'profile'], 'Profile'],
  [['notifications', 'notification', 'bell', 'alarm'], 'Notifications'],
  [['cart', 'basket', 'bag', 'shopping'], 'Cart'],
  [['refresh', 'reload', 'sync', 'redo', 'arrow-clockwise'], 'Refresh'],
  [['send', 'paper-plane', 'paperplane'], 'Send'],
  [['camera'], 'Take photo'],
  [['mic', 'microphone'], 'Record'],
  [['play'], 'Play'],
  [['pause'], 'Pause'],
  [['download'], 'Download'],
  [['filter', 'funnel'], 'Filter'],
  [['more', 'ellipsis', 'dots', 'kebab'], 'More options'],
  [['info', 'information'], 'Information'],
  [['help', 'question', 'questionmark'], 'Help'],
  [['copy', 'clipboard', 'duplicate'], 'Copy'],
  [['bookmark'], 'Save'],
  [['logout', 'log-out', 'exit', 'sign-out'], 'Sign out'],
  [['mail', 'email', 'envelope'], 'Email'],
  [['call', 'phone', 'telephone'], 'Call'],
  [['calendar'], 'Calendar'],
  [['location', 'map-marker', 'pin', 'mappin', 'locate'], 'Location'],
  [['eye-off', 'eye-slash', 'visibility-off'], 'Hide'],
  [['eye', 'visibility'], 'Show'],
  [['lock'], 'Lock'],
];
const ICON_STYLE = new Set(['outline', 'outlined', 'sharp', 'fill', 'filled', 'circle', 'square', 'alt', 'o', 'ios', 'md', 'solid', 'regular', 'light', 'round', 'rounded', 'two', 'tone', 'badge']);
const IMAGE_EXTENSIONS = new Set(['png', 'jpg', 'jpeg', 'webp', 'svg', 'gif']);

function labelOf(key: string): string | undefined {
  return ICON_LABELS.find(([keys]) => keys.includes(key))?.[1];
}

/** The label for an icon name ("trash-outline", "chevron.left", "ios-share"), or undefined for an unknown icon. */
export function iconLabel(name: string): string | undefined {
  let base = name.slice(name.lastIndexOf('/') + 1).split('@')[0];
  if (base.includes('.') && IMAGE_EXTENSIONS.has(base.slice(base.lastIndexOf('.') + 1).toLowerCase())) base = base.slice(0, base.lastIndexOf('.'));
  const words = base.replace(/([a-z])([A-Z])/g, '$1-$2').toLowerCase().split(/[-_. ]/).filter((w) => w && !ICON_STYLE.has(w));
  if (!words.length) return undefined;
  // Two-word names first ("eye-off", "arrow-back"), then single words in order.
  const whole = labelOf(words.join('-'));
  if (whole) return whole;
  for (let i = 0; i < words.length - 1; i++) {
    const pair = labelOf(`${words[i]}-${words[i + 1]}`);
    if (pair) return pair;
  }
  for (const w of words) {
    const one = labelOf(w);
    if (one) return one;
  }
  return undefined;
}

/** A label suggested by what the element shows: an icon's name, or an image's file name. */
export function suggestedLabel(tag: Tag): string | undefined {
  for (const t of [tag, ...descendants(tag)]) {
    const name = literal(attr(t, 'name'));
    if (name !== undefined && name !== 'true') return iconLabel(name) ?? humanize(name);
    const source = raw(attr(t, 'source'));
    if (!source) continue;
    const file = /require\(\s*['"]([^'"]+)['"]\s*\)/.exec(source)?.[1] ?? /uri\s*:\s*['"]([^'"]+)['"]/.exec(source)?.[1];
    if (file) return iconLabel(file) ?? humanize(file);
  }
  return undefined;
}

/** The purpose a field shows from the code: its keyboard type. */
export function purposeOf(tag: Tag): string | undefined {
  switch (literal(attr(tag, 'keyboardType'))) {
    case 'email-address': return 'email';
    case 'phone-pad': return 'tel';
    default: return undefined;
  }
}

/** The problems of a React Native element ([component] is its name in react-native), as rule and message. */
export function problems(tag: Tag, component: string): { rule: string; message: string }[] {
  const out: { rule: string; message: string }[] = [];
  const report = (rule: string, message: string) => out.push({ rule, message });
  const pressable = has(tag, 'onPress', 'onLongPress');
  const hiddenFromReaders = literal(attr(tag, 'accessible')) === 'false'
    || literal(attr(tag, 'accessibilityElementsHidden', 'aria-hidden')) === 'true'
    || !!literal(attr(tag, 'importantForAccessibility'))?.startsWith('no');
  if (TOUCHABLES.has(component) && has(tag, 'onPressIn') && !pressable && literal(attr(tag, 'disabled')) !== 'true') {
    report('pointer-down', 'Acts when the finger goes down (onPressIn): people cannot slide away to cancel a wrong touch. Use onPress');
  }
  if (component === 'View' && has(tag, 'onTouchStart') && !has(tag, 'onTouchEnd', 'onResponderRelease', 'onMoveShouldSetResponder')) {
    report('pointer-down', 'Acts on onTouchStart, when the finger goes down: people cannot slide away to cancel. Act on release (onTouchEnd, or a Pressable\'s onPress)');
  }
  if (TOUCHABLES.has(component) && pressable && !hiddenFromReaders) {
    if (!has(tag, 'accessibilityRole', 'role')) {
      report('missing-role', 'Pressable element without accessibilityRole: the screen reader does not say what it is');
    }
    if (!has(tag, 'accessibilityLabel', 'aria-label', 'accessibilityLabelledBy', 'aria-labelledby') && !hasContentText(tag) && !hasLabelledChild(tag)) {
      report('missing-label', 'Pressable element without text or accessibilityLabel: the screen reader announces no name');
    }
    if (literal(attr(tag, 'focusable')) === 'false' || literal(attr(tag, 'tabIndex')) === '-1') {
      report('keyboard-unreachable', 'focusable={false} / tabIndex={-1}: on Android a keyboard, D-pad or Switch Access cannot activate it');
    }
  } else if (component === 'Image' || component === 'ImageBackground') {
    const labelled = has(tag, 'accessibilityLabel', 'aria-label', 'alt');
    if (!labelled && !hiddenFromReaders && literal(attr(tag, 'accessible')) === 'true') {
      report('image-label', 'Accessible image without accessibilityLabel: the screen reader cannot describe it');
    }
  } else if (component === 'Text') {
    if (literal(attr(tag, 'allowFontScaling')) === 'false') report('no-font-scaling', 'allowFontScaling={false}: this text ignores the user\'s text size');
    const m = Number(literal(attr(tag, 'maxFontSizeMultiplier')));
    if (m > 0 && m < 2) report('max-font-scale', `maxFontSizeMultiplier={${m}}: this text cannot reach 200% of its size`);
  } else if (component === 'TextInput') {
    if (literal(attr(tag, 'allowFontScaling')) === 'false') report('no-font-scaling', 'allowFontScaling={false}: this field ignores the user\'s text size');
    const named = has(tag, 'accessibilityLabel', 'aria-label', 'accessibilityLabelledBy', 'aria-labelledby');
    if (!named && has(tag, 'placeholder')) report('placeholder-label', 'Text field named by its placeholder only: the placeholder disappears as people type');
    const purpose = purposeOf(tag);
    if (purpose && !has(tag, 'autoComplete', 'textContentType')) {
      report('input-purpose', `This field does not declare its purpose: set autoComplete="${purpose}" for autofill and assistive technologies`);
    }
  } else if (component === 'View') {
    const touch = has(tag, 'onStartShouldSetResponder', 'onResponderRelease', 'onTouchEnd');
    const drags = has(tag, 'onMoveShouldSetResponder', 'onMoveShouldSetResponderCapture');
    if (touch && !drags && !has(tag, 'accessible', 'accessibilityRole', 'role')) {
      report('touch-only', 'Responds to touch but is not an accessible element: screen readers, switch control and keyboards cannot reach it');
    }
    const role = literal(attr(tag, 'accessibilityRole', 'role'));
    if ((role === 'adjustable' || role === 'slider') && (!has(tag, 'accessibilityActions') || !has(tag, 'onAccessibilityAction'))) {
      report('adjustable-no-actions', 'Adjustable element without increment and decrement actions: screen readers cannot change its value');
    }
  }
  return out;
}

/** A child that carries the name (an icon or image with a label). */
function hasLabelledChild(tag: Tag): boolean {
  return descendants(tag).some((t) => has(t, 'accessibilityLabel', 'aria-label', 'alt'));
}

/** The problems of every React Native element of a file; none when it imports nothing from react-native. */
export function check(path: string, text: string): Problem[] {
  const imports = reactNativeImports(text);
  if (!imports.size) return [];
  const file = parseJsx(path, text);
  const out: Problem[] = [];
  const visit = (node: ts.Node): void => {
    const tag = ts.isJsxElement(node) ? node.openingElement : ts.isJsxSelfClosingElement(node) ? node : undefined;
    const component = tag && imports.get(tag.tagName.getText(file));
    if (tag && component) {
      for (const p of problems(tag, component)) out.push({ ...p, tag, start: tag.tagName.getStart(file), end: tag.tagName.getEnd() });
    }
    node.forEachChild(visit);
  };
  file.forEachChild(visit);
  return out;
}

/** The JSX element that starts on [line] (1-based): where an audit issue's element is created. */
export function tagAt(file: ts.SourceFile, line: number): Tag | undefined {
  return tagAtLine(file, line);
}

/** The JSX element whose tag name starts at [offset]. */
export function tagNamedAt(file: ts.SourceFile, offset: number): Tag | undefined {
  let found: Tag | undefined;
  const visit = (node: ts.Node): void => {
    if (found || offset < node.getFullStart() || offset > node.getEnd()) return;
    const tag = ts.isJsxElement(node) ? node.openingElement : ts.isJsxSelfClosingElement(node) ? node : undefined;
    if (tag && tag.tagName.getStart(file) === offset) {
      found = tag;
      return;
    }
    node.forEachChild(visit);
  };
  file.forEachChild(visit);
  return found;
}

function firstLine(value: string): string {
  const lines = value.split('\n');
  return lines.length > 1 ? `${lines[0]}…` : value;
}

/** Adds `name=value` after the tag name ([name] may hold several attributes, the last one taking [value]). */
function addAttribute(tag: Tag, name: string, value: string, label?: string): Fix {
  const at = tag.tagName.getEnd();
  return {
    title: label ?? `Add ${name}=${firstLine(value)}`,
    family: label && !label.includes('"') ? label : `Add ${name}`,
    edits: [{ start: at, end: at, text: ` ${name}=${value}` }],
  };
}

function removeAttribute(tag: Tag, name: string): Fix | undefined {
  const a = attr(tag, name);
  if (!a) return undefined;
  const text = tag.getSourceFile().text;
  // Also the space before it.
  let start = a.getStart();
  while (start > 0 && /\s/.test(text[start - 1])) start--;
  return { title: `Remove ${name}`, family: `Remove ${name}`, edits: [{ start, end: a.getEnd(), text: '' }] };
}

/** Renames an attribute, keeping its value (onPressIn → onPress: act when the finger is lifted). */
function renameAttribute(tag: Tag, from: string, to: string): Fix | undefined {
  const a = attr(tag, from);
  if (!a) return undefined;
  const title = `Act on release: rename ${from} to ${to}`;
  return { title, family: title, edits: [{ start: a.name.getStart(), end: a.name.getEnd(), text: to }] };
}

function underlineFix(tag: Tag): Fix[] {
  const style = attr(tag, 'style');
  if (!style) return [addAttribute(tag, 'style', "{{ textDecorationLine: 'underline' }}", 'Underline the link')];
  if (!raw(style)?.startsWith('{{')) return [];
  const at = style.initializer!.getStart() + 2; // after {{
  return [{ title: 'Underline the link', family: 'Underline the link', edits: [{ start: at, end: at, text: " textDecorationLine: 'underline'," }] }];
}

/** The fixes for an issue of [rule] on [tag] (shared by the checks as you type and the audit's issues). */
export function fixesFor(rule: string, tag: Tag, message = ''): Fix[] {
  const label = suggestedLabel(tag) ?? '';
  const defined = (fixes: (Fix | undefined)[]) => fixes.filter((f): f is Fix => !!f);
  switch (rule) {
    case 'missing-role': return [addAttribute(tag, 'accessibilityRole', '"button"')];
    case 'touch-only': return [addAttribute(tag, 'accessible accessibilityRole', '"button"', 'Make it an accessible button')];
    case 'heading-not-marked': return [addAttribute(tag, 'accessibilityRole', '"header"')];
    case 'missing-label': return [addAttribute(tag, 'accessibilityLabel', `"${label}"`)];
    case 'image-label': return [
      addAttribute(tag, 'accessibilityLabel', `"${label}"`),
      addAttribute(tag, 'accessible', '{false}', 'Mark the image as decorative (accessible={false})'),
    ];
    case 'input-label':
    case 'placeholder-label': {
      const placeholder = literal(attr(tag, 'placeholder'));
      return [addAttribute(tag, 'accessibilityLabel', `"${placeholder === 'true' ? '' : placeholder ?? ''}"`)];
    }
    case 'input-purpose': {
      const purpose = /autoComplete="([^"]+)"/.exec(message)?.[1] ?? purposeOf(tag);
      return purpose ? [addAttribute(tag, 'autoComplete', `"${purpose}"`)] : [];
    }
    case 'no-font-scaling': return defined([removeAttribute(tag, 'allowFontScaling')]);
    case 'max-font-scale': return defined([removeAttribute(tag, 'maxFontSizeMultiplier')]);
    case 'keyboard-unreachable': return defined([removeAttribute(tag, 'focusable'), removeAttribute(tag, 'tabIndex')]);
    case 'adjustable-no-actions': return [addAttribute(
      tag,
      'accessibilityActions',
      "{[{ name: 'increment' }, { name: 'decrement' }]} onAccessibilityAction={(event) => {\n"
        + "  // TODO: change the value by one step\n  if (event.nativeEvent.actionName === 'increment') {} else {}\n}}",
      'Add increment and decrement actions',
    )];
    case 'link-colour-only': return underlineFix(tag);
    case 'pointer-down': return defined([renameAttribute(tag, 'onPressIn', 'onPress'), renameAttribute(tag, 'onTouchStart', 'onTouchEnd')]);
    default: return [];
  }
}

/**
 * Edits applied together: inserts at one place are joined in order, and an edit overlapping one already kept is
 * left out (it would change text another fix rewrites).
 */
export function combine(edits: Edit[]): Edit[] {
  const out: Edit[] = [];
  for (const e of edits) {
    const same = out.find((o) => o.start === e.start && o.end === e.end && o.start === o.end);
    if (same && e.start === e.end) {
      same.text += e.text;
      continue;
    }
    if (out.some((o) => e.start < o.end && o.start < e.end)) continue;
    out.push({ ...e });
  }
  return out.sort((a, b) => a.start - b.start);
}

/** [text] with [edits] applied (for the tests, and to preview a fix). */
export function apply(text: string, edits: Edit[]): string {
  let out = text;
  for (const e of combine(edits).sort((a, b) => b.start - a.start)) out = out.slice(0, e.start) + e.text + out.slice(e.end);
  return out;
}
