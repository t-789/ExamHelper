import { renderAuthView } from './form.js';

export function renderLogin(ctx) {
  return renderAuthView(ctx, 'login');
}