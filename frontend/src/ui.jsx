import React, { useRef } from 'react';
import * as Collapsible from '@radix-ui/react-collapsible';
import * as Dialog from '@radix-ui/react-dialog';
import { Slot } from '@radix-ui/react-slot';
import * as Tabs from '@radix-ui/react-tabs';
import { clsx } from 'clsx';
import { twMerge } from 'tailwind-merge';
import { cva } from 'class-variance-authority';

export function cn(...inputs) {
  return twMerge(clsx(inputs));
}

const buttonVariants = cva('button', {
  variants: {
    variant: { outline: '', default: 'primary', ghost: 'plain' },
    size: { default: '', sm: 'small' },
  },
});

export function Button({ asChild = false, variant, size, className, ...props }) {
  const Component = asChild ? Slot : 'button';
  return <Component data-slot="button" className={cn(buttonVariants({ variant, size }), className)} {...props}/>;
}

export function TabsList({ className, ...props }) {
  return <Tabs.List data-slot="tabs-list" className={cn('flex w-fit max-w-full flex-wrap gap-0.5 rounded-lg border border-line bg-surface p-0.5', className)} {...props}/>;
}

export function TabsTrigger({ className, ...props }) {
  return <Tabs.Trigger data-slot="tabs-trigger" className={cn('inline-flex min-h-9 items-center gap-1.5 rounded-md border border-transparent px-2.5 text-sm text-muted data-[state=active]:border-line data-[state=active]:bg-paper data-[state=active]:font-semibold data-[state=active]:text-ink', className)} {...props}/>;
}

export function DialogPanel({ close, className, descriptionId, children }) {
  const opener = useRef(document.activeElement);
  return <Dialog.Root open onOpenChange={open => { if (!open) close(); }}>
    <Dialog.Portal>
      <Dialog.Overlay data-slot="dialog-overlay" className="dialog-overlay"/>
      <Dialog.Content data-slot="dialog-content" className={cn('dialog-panel', className)}
        aria-describedby={descriptionId} onPointerDownOutside={event => event.preventDefault()}
        onCloseAutoFocus={event => { event.preventDefault(); opener.current?.focus(); }}>
        {children}
      </Dialog.Content>
    </Dialog.Portal>
  </Dialog.Root>;
}

export const DialogTitle = Dialog.Title;
export { Collapsible, Tabs };
