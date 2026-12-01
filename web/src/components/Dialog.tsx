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
      <div class="stack-md">
        <h2 id={titleId} class="section-title">{title}</h2>
        {children}
      </div>
    </dialog>
  );
}

export function DeleteDialog({ title, onClose, onDelete }: {
  title: string;
  onClose: () => void;
  onDelete: () => void;
}) {
  return (
    <Dialog title={`删除「${title}」？`} titleId="delete-title" onClose={onClose}>
      <p class="muted">删除后将无法恢复。</p>
      <div class="row-wrap">
        <button type="button" class="btn" autoFocus onClick={onClose}>取消</button>
        <button type="button" class="btn btn-danger" onClick={onDelete}>确认删除</button>
      </div>
    </Dialog>
  );
}
