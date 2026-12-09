// Icon buttons in a row, like the IDE's action toolbars; icons are VS Code's codicons.
export function Icon({ name, spin }: { name: string; spin?: boolean }) {
  return <i className={`codicon codicon-${name}${spin ? ' codicon-modifier-spin' : ''}`} aria-hidden="true" />;
}

export function ToolbarButton(props: { icon: string; title: string; disabled?: boolean; checked?: boolean; className?: string; onClick(): void }) {
  const classes = ['toolbar-button', props.checked ? 'checked' : '', props.className ?? ''].filter(Boolean).join(' ');
  return (
    <button className={classes} title={props.title} aria-label={props.title} aria-pressed={props.checked} disabled={props.disabled} onClick={props.onClick}>
      <Icon name={props.icon} />
    </button>
  );
}
