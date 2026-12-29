import { path as treePath } from 'lib/tree/tree';
import type { Shape, TreePath } from 'lib/tree/types';

import { makeShapesFromUci } from '@/autoShape';
import type AnalyseCtrl from '@/ctrl';
import { exerciseOf } from '../chessmenStudy'; // chessmen M-294

export type Feedback = 'play' | 'good' | 'bad' | 'end';

export interface State {
  feedback: Feedback;
  comment?: string;
  hint?: string;
  showHint: boolean;
  init: boolean; // on root path
  cmMain?: TreePath; // chessmen M-294: after an accepted other move, where the main line goes on
}

export default class GamebookPlayCtrl {
  state: State;
  private cmCarry?: string; // chessmen M-305: the start text, shown again after the first move is played by itself

  constructor(
    readonly root: AnalyseCtrl,
    readonly chapterId: string,
    readonly redraw: () => void,
  ) {
    this.makeState();
  }

  private readonly makeState = (): void => {
    const node = this.root.node;
    const nodeComment = (node.comments || [])[0];
    const state: Partial<State> = {
      init: this.root.path === '',
      comment: nodeComment ? nodeComment.text : undefined,
      showHint: false,
    };
    const parPath = treePath.init(this.root.path);
    const parNode = this.root.tree.nodeAtPath(parPath);
    // chessmen M-294: [%cm_exercise q h x acc] (chess.men lesson tag): the question, the hint, the explanation after
    // the right move, and other accepted first moves; comments that hold only our commands count as no comment
    const ex = exerciseOf(node),
      parEx = exerciseOf(parNode);
    const cmJoin = (...t: (string | undefined)[]) =>
      t.map(s => s?.replace(/\[%cm_[^\]]*\]/g, '').trim()).filter(Boolean).join('\n\n') || undefined;
    state.comment = cmJoin(state.comment);
    if (this.cmCarry !== undefined && this.root.path.length === 2 && this.root.onMainline) {
      state.comment = cmJoin(this.cmCarry, state.comment);
      this.cmCarry = undefined;
    }
    const cmAccepted =
      !this.root.onMainline &&
      this.root.tree.pathIsMainline(parPath) &&
      !!parEx &&
      !!node.san &&
      parEx.acc.some(m => m.replace(/[+#!?]/g, '') === node.san!.replace(/[+#!?]/g, ''));
    if (
      (this.root.onMainline && !node.children[0]) ||
      (!this.root.onMainline && !this.root.tree.pathIsMainline(parPath))
    ) {
      state.feedback = 'end';
      if (this.root.onMainline && parEx?.x) state.comment = cmJoin(parEx.x, state.comment);
    } else if (this.isMyMove()) {
      state.feedback = 'play';
      state.hint = node.gamebook?.hint ?? ex?.h;
      if (ex?.q) state.comment = cmJoin(state.comment, ex.q);
    } else if (this.root.onMainline) {
      state.feedback = 'good';
      if (parEx?.x) state.comment = cmJoin(state.comment, parEx.x);
    } else if (cmAccepted) {
      state.feedback = 'good';
      state.comment = cmJoin(parEx!.x) || i18n.study.goodMove;
      const main = parNode.children[0];
      state.cmMain = parPath + main.id + (main.children[0] ? main.children[0].id : '');
    } else {
      state.feedback = 'bad';
      if (!state.comment) state.comment = parNode.children[0].gamebook?.deviation;
    }
    this.state = state as State;
    // chessmen M-305: an exercise that starts with the other side's move: play that move by itself
    if (state.init && state.feedback === 'good' && exerciseOf(node.children[0])) {
      this.cmCarry = state.comment;
      setTimeout(() => this.root.path === '' && this.next(), 600);
    } else if (!state.comment) {
      if (state.feedback === 'good') setTimeout(this.next, this.root.path ? 1000 : 300);
      else if (state.feedback === 'bad') setTimeout(this.retry, 800);
    }
  };

  isMyMove = () => this.root.turnColor() === this.root.data.orientation;

  movableColor = () =>
    ['play', 'good'].includes(this.state.feedback) ? this.root.data.orientation : undefined;

  retry = () => {
    let path = this.root.path;
    while (path && !this.root.tree.pathIsMainline(path)) path = treePath.init(path);
    this.root.userJump(path);
    this.redraw();
  };

  next = () => {
    if (this.state.cmMain !== undefined) {
      // chessmen M-294: an accepted other move: on with the main line
      this.root.userJump(this.state.cmMain);
      return this.redraw();
    }
    if (!this.isMyMove()) {
      const child = this.root.node.children[0];
      if (child) this.root.userJump(this.root.path + child.id);
    }
    this.redraw();
  };

  onSpace = () => {
    switch (this.state.feedback) {
      case 'bad':
        this.retry();
        break;
      case 'end': {
        this.root.study!.goToNextChapter();
        break;
      }
      default:
        this.next();
    }
  };

  onPremoveSet = () => {
    this.next();
  };

  hint = () => {
    if (this.state.hint) this.state.showHint = !this.state.showHint;
  };

  solution = () => {
    this.root.chessground.setShapes(
      makeShapesFromUci(this.root.turnColor(), 'green', this.root.node.children[0].uci),
    );
  };

  canJumpTo = (path: TreePath) => treePath.contains(this.root.path, path);

  onJump = () => {
    this.makeState();
    // wait for the root ctrl to make the move
    setTimeout(() => this.root.withCg(cg => cg.playPremove()), 100);
  };

  onShapeChange = (shapes: Shape[]) => {
    const node = this.root.node;
    if (node.gamebook?.shapes && !shapes.length) {
      node.shapes = node.gamebook.shapes.slice(0);
      this.root.jump(this.root.path);
    }
  };
}
