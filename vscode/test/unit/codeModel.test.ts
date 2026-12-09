import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { CodeModel, diskText, importsPreview, libDirsFor, parse, previewCalls, spreadsProps } from '../../src/editor/codeModel';

// The cases of the plugin's DeclaredPropsTest, plus memo / forwardRef and an identifier argument.
let dir: string;
let model: CodeModel;

function write(name: string, text: string): string {
  const file = path.join(dir, name);
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, text);
  return file;
}

beforeAll(() => {
  dir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'dockside-code-')));
  write('tsconfig.json', JSON.stringify({ compilerOptions: { strict: true, jsx: 'react-jsx', baseUrl: '.', paths: { '@/*': ['src/*'] } } }));
  write('src/components/Header.tsx', `
interface HeaderProps {
  showSignIn?: boolean;
  size?: 'small' | 'large';
  title: string;
  count?: number;
  onClose?: () => void;
  children?: unknown;
}
export function Header({ showSignIn = false, size = 'small', count = 2 }: HeaderProps) {
  return null;
}
`);
  write('src/components/Badge.tsx', `
const memo = <T,>(f: T): T => f;
type BadgeProps = { label: string; tone?: "info" | "warn" };
export const Badge = memo(({ label, tone = "info" }: BadgeProps) => null);
export default Badge;
`);
  // The vscode package's own TypeScript stands for the project's.
  model = new CodeModel(diskText, () => [path.join(__dirname, '../../node_modules/typescript/lib')]);
});

afterAll(() => {
  model.dispose();
  fs.rmSync(dir, { recursive: true, force: true });
});

describe('declared props', () => {
  it('reads the wrapped component through an import, with defaults and optionality', () => {
    const screen = write('src/screens/Preview.tsx', `import { preview } from 'dockside-preview';
import { Header } from '../components/Header';
const store = {};
preview(
  <Provider store={store}>
    <NavigationContainer>
      <Header title="Hi" />
    </NavigationContainer>
  </Provider>,
);
`);
    const declared = Object.fromEntries(model.declaredProps(screen, 3).map((d) => [d.name, d]));
    expect(Object.keys(declared)).toEqual(['showSignIn', 'size', 'title', 'count', 'onClose']);
    expect(declared.showSignIn).toMatchObject({ optional: true, defaultText: 'false' });
    expect(declared.showSignIn.typeText).toMatch(/boolean/);
    expect(declared.size.typeText).toMatch(/"small" \| "large"/);
    expect(declared.size.defaultText).toBe("'small'");
    expect(declared.count).toMatchObject({ defaultText: '2' });
    expect(declared.onClose.typeText).toMatch(/=>/);
    expect(declared.title.optional).toBe(false);
  });

  it('follows a path alias, a default export, memo and an identifier argument', () => {
    const screen = write('src/screens/Badges.tsx', `import { preview } from 'dockside-preview';
import Badge from '@/components/Badge';
preview(<Badge label="New" />);
preview(Badge);
`);
    for (const line of [2, 3]) {
      const declared = model.declaredProps(screen, line);
      expect(declared.map((d) => d.name)).toEqual(['label', 'tone']);
      expect(declared[1]).toMatchObject({ optional: true, defaultText: '"info"' });
    }
  });

  it('stops at a wrapper whose attribute the form could edit', () => {
    const screen = write('src/screens/Wrapped.tsx', `import { preview } from 'dockside-preview';
import { Header } from '../components/Header';
function Frame({ padded }: { padded?: boolean; children?: unknown }) { return null; }
preview(<Frame padded><Header title="Hi" /></Frame>);
`);
    expect(model.declaredProps(screen, 3).map((d) => d.name)).toEqual(['padded']);
  });

  it('gives nothing for a call with no component it can resolve', () => {
    const screen = write('src/screens/Nothing.tsx', `import { preview } from 'dockside-preview';\npreview(<Unknown />);\n`);
    expect(model.declaredProps(screen, 1)).toEqual([]);
  });
});

describe('lib folders', () => {
  it('looks in the project, its parents, then VS Code', () => {
    expect(libDirsFor('/app')('/w/p')).toEqual([
      '/w/p/node_modules/typescript/lib',
      '/w/node_modules/typescript/lib',
      '/node_modules/typescript/lib',
      '/app/extensions/node_modules/typescript/lib',
    ]);
  });
});

describe('syntax questions', () => {
  it('counts unqualified preview calls only', () => {
    const file = parse('/a.tsx', `import { preview } from 'dockside-preview';\npreview(<A />);\nx.preview(<B />);\npreview(<C />);\n`);
    expect(previewCalls(file)).toHaveLength(2);
    expect(importsPreview(file.text)).toBe(true);
    expect(importsPreview('preview(<A />)')).toBe(false);
  });

  it('tells whether the tag on a line spreads props', () => {
    const file = parse('/a.tsx', `const a = (\n  <View {...rest} style={s} />\n);\nconst b = <Text style={s} />;\n`);
    expect(spreadsProps(file, 1)).toBe(true);
    expect(spreadsProps(file, 3)).toBe(false);
    expect(spreadsProps(file, 0)).toBe(false);
  });
});
