import { renderAuthView } from './form.js';

export function renderRegister(ctx) {
  return renderAuthView(ctx, 'register');
}