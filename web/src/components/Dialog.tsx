import type { ComponentChildren } from 'preact';
import { useEffect, useRef } from 'preact/hooks';

export function Dialog({ title, titleId, onClose, children }: {
  title: string;
  titleId: string;
  onClose: () => void;
  children: ComponentChildren;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const element = dialog.current;
    const trigger = document.activeElement;
    if (typeof element?.showModal === 'function') element.showModal();
    else element?.setAttribute('open', '');
    return () => {
      if (element?.open) element.close?.();
      if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus();
    };
  }, []);
  return (
    <dialog
      ref={dialog}
      class="modal-panel ink-dialog"
      aria-labelledby={titleId}
      onCancel={(event) => {
        event.preventDefault();
        onClose();
      }}
    >
      <header class="dialog-header">
        <h2 id={titleId} class="section-title">{title}</h2>
        <button type="button" class="btn btn-sm btn-ghost dialog-close" aria-label="关闭" onClick={onClose}>×</button>
      </header>
      <div class="dialog-body stack-md">
        {children}
      </div>
    </dialog>
  );
}

export function DeleteDialog({ title, warning, onClose, onDelete }: {
  title: string;
  warning?: string;
  onClose: () => void;
  onDelete: () => void;
}) {
  return (
    <Dialog title={`将「${title}」移入回收站？`} titleId="delete-title" onClose={onClose}>
      <p class="muted">可在回收站保留期内恢复。</p>
      {warning && <p class="notice notice-brass" role="note">{warning}</p>}
      <div class="row-wrap">
        <button type="button" class="btn" autoFocus onClick={onClose}>取消</button>
        <button type="button" class="btn btn-danger" onClick={onDelete}>移入回收站</button>
      </div>
    </Dialog>
  );
}
