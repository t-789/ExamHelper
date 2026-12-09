import { test } from 'node:test';
import { installFakeDom } from './fake-dom.js';
import model from './model.test.js';
import apiStore from './api-store.test.js';
import polling from './polling.test.js';
import router from './router.test.js';
import auth from './auth.test.js';
import home from './home.test.js';
import upload from './upload.test.js';
import indexing from './indexing.test.js';
import generate from './generate.test.js';
import generateView from './generate-view.test.js';
import taskState from './task-state.test.js';
import agentTrace from './agent-trace.test.js';
import guideSanitize from './guide-sanitize.test.js';
import guideStudy from './guide-study.test.js';
import citations from './citations.test.js';
import guideDownload from './guide-download.test.js';
import tokenDashboard from './token-dashboard.test.js';
import reviewList from './review-list.test.js';
import adminUsers from './admin-users.test.js';
import adminActions from './admin-actions.test.js';
import inviteBatch from './invite-batch.test.js';
import inviteList from './invite-list.test.js';
import audit from './audit.test.js';
import feedback from './feedback.test.js';
import accessibility from './accessibility.test.js';
import security from './security.test.js';
import progress from './progress.test.js';
import cancelFlow from './cancel-flow.test.js';
import taskCancel from './task-cancel.test.js';
import chunkUpload from './chunk-upload.test.js';
import documents from './documents.test.js';
import i18n from './i18n.test.js';

const suites = [
  model,
  apiStore,
  polling,
  router,
  auth,
  home,
  upload,
  indexing,
  generate,
  generateView,
  taskState,
  agentTrace,
  guideSanitize,
  guideStudy,
  citations,
  guideDownload,
  tokenDashboard,
  reviewList,
  adminUsers,
  adminActions,
  inviteBatch,
  inviteList,
  audit,
  feedback,
  accessibility,
  security,
  progress,
  cancelFlow,
  taskCancel,
  chunkUpload,
  documents,
  i18n
];

installFakeDom();

for (const suite of suites) {
  for (const [title, run] of suite.tests) {
    test(`${suite.name} · ${title}`, async () => {
      await run();
    });
  }
}