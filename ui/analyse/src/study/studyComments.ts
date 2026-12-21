import { h, type VNode } from 'snabbdom';

import { cmText } from 'lib/chessmenText';
import { licon } from 'lib/licon';
import { richHTML } from 'lib/richText';
import { bind, confirm } from 'lib/view';
import { profileUrl } from 'lib/view/userLink';

import type AnalyseCtrl from '@/ctrl';
import { nodeFullName } from '@/view/util';

import type StudyCtrl from './studyCtrl';

export type AuthorObj = {
  id: string;
  name: string; // contains the title
};
export type Author = AuthorObj | string;

function authorDom(author: Author, names?: Record<string, string>): string | VNode {
  if (!author) return 'Unknown';
  if (typeof author === 'string') return author;
  // chessmen: in a coaching lesson, the name from chess.men, with no link to the account
  const name = names?.[author.id];
  if (name) return h('span.user-link.cm-lesson-name', name);
  return h('span.user-link.ulpt', { attrs: { 'data-href': profileUrl(author.id) } }, author.name);
}

export const isAuthorObj = (author: Author): author is AuthorObj => typeof author === 'object';

export const authorText = (author?: Author): string =>
  !author ? 'Unknown' : typeof author === 'string' ? author : author.name;

export function currentComments(ctrl: AnalyseCtrl, includingMine: boolean): VNode | undefined {
  const node = ctrl.node;
  const comments = [...(node.startingComments || []), ...(node.comments || [])];
  if (!comments.length) return undefined;
  const study: StudyCtrl = ctrl.study!;
  const chapter = study.currentChapter();
  return h(
    'div',
    comments.map(comment => {
      const by: Author = comment.by;
      const isMine = isAuthorObj(by) && by.id === ctrl.opts.userId;
      if (!includingMine && isMine) return undefined;
      return h('div.study__comment.' + comment.id, [
        study.members.canContribute() && study.vm.mode.write
          ? h('a.edit', {
              attrs: { 'data-icon': licon.Trash, title: i18n.site.delete }, // chessmen: CM-P050, was 'Delete'
              hook: bind('click', async () => {
                const who = (isAuthorObj(by) && study.data.chessmenNames?.[by.id]) || authorText(by);
                // chessmen: CM-P050, one sentence in the visitor's language
                if (await confirm(cmText('study.comment.deleteConfirm', "Delete {0}'s comment?", who))) {
                  study.commentForm.delete(chapter.id, ctrl.path, comment.id);
                  ctrl.redraw();
                }
              }),
            })
          : null,
        authorDom(by, study.data.chessmenNames),
        ...(node.san ? [' on ', h('span.node', nodeFullName(node))] : []),
        ': ',
        h('div.text', { hook: richHTML(comment.text) }),
      ]);
    }),
  );
}
