export const defaultProfile=()=>({shortNames:{},teamColors:{},swapped:false});
export function elapsedLabel(snapshot,serverNowMs) {
 if(snapshot.status==='PLANNED'||!snapshot.startedAt)return '00:00';
 const start=Date.parse(snapshot.startedAt);
 const end=snapshot.status==='FINISHED'?Date.parse(snapshot.endedAt):serverNowMs;
 const seconds=Number.isFinite(end-start)?Math.max(0,Math.floor((end-start)/1000)):0;
 return `${String(Math.floor(seconds/60)).padStart(2,'0')}:${String(seconds%60).padStart(2,'0')}`;
}
export class ClockAnchor {
 constructor(now=()=>performance.now()){this.now=now;}
 accept(snapshot){this.snapshot=snapshot;this.server=Date.parse(snapshot.serverNow);this.anchor=this.now();}
 label(){return this.snapshot?elapsedLabel(this.snapshot,this.server+Math.max(0,this.now()-this.anchor)):'00:00';}
}
export function scoreboardTeams(snapshot,profile=snapshot.profile) {
 const teams=snapshot.teams.map(team=>({...team,teamName:profile.shortNames[team.teamId]??team.teamName,
  color:profile.teamColors[team.teamId]}));
 return profile.swapped?teams.reverse():teams;
}
export function validateSnapshot(snapshot,matchId) {
 if(snapshot?.matchId!==matchId||!Array.isArray(snapshot.teams)||snapshot.teams.length!==2||
  !['PLANNED','IN_PROGRESS','FINISHED'].includes(snapshot.status)||!Number.isFinite(Date.parse(snapshot.serverNow))||
  (snapshot.status!=='PLANNED'&&!Number.isFinite(Date.parse(snapshot.startedAt)))||
  (snapshot.status==='FINISHED'&&!Number.isFinite(Date.parse(snapshot.endedAt)))||
  snapshot.teams.some(t=>typeof t.teamName!=='string'||typeof t.teamId!=='string'||!Number.isInteger(t.score)||t.score<0)||
  !snapshot.profile||typeof snapshot.profile.swapped!=='boolean'||!snapshot.profile.shortNames||!snapshot.profile.teamColors)
  throw Error('Некорректные данные табло');
 return snapshot;
}

// Protected snapshots from older backends carry no journal cursor. Treat incompatible
// optional metadata the same way so it cannot interrupt the authoritative score.
export function readGoalMotion(snapshot) {
 const motion = snapshot.goalMotion;
 if (!motion) return null;
 const { revision, lastInvalidationRevision, lastSequenceNumber, latestGoals } = motion;
 const nonnegative = value => Number.isSafeInteger(value) && value >= 0;
 if (![revision, lastInvalidationRevision, lastSequenceNumber].every(nonnegative) ||
     lastInvalidationRevision > revision || !Array.isArray(latestGoals) || latestGoals.length > snapshot.teams.length) return null;
 const teamIds = new Set(snapshot.teams.map(team => team.teamId));
 const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;
 for (const goal of latestGoals) {
  if (!goal || typeof goal.id !== 'string' || !uuid.test(goal.id) || !teamIds.delete(goal.teamId) ||
      !nonnegative(goal.sequenceNumber) || goal.sequenceNumber === 0 || goal.sequenceNumber > lastSequenceNumber) return null;
 }
 return motion;
}

export function goalMotionTeams(previous, current, sequenceWatermark) {
 const before = previous?.goalMotion, after = current.goalMotion;
 if (!before || !after || after.revision <= before.revision ||
     after.lastInvalidationRevision > before.revision || current.status === 'PLANNED') return new Set();

 const previousScores = new Map(previous.teams.map(team => [team.teamId, team.score]));
 const counts = new Map(current.teams.map(team => [team.teamId, team.score]));
 const previousIds = new Set(before.latestGoals.map(goal => goal.id));
 return new Set(after.latestGoals.filter(goal => goal.sequenceNumber > sequenceWatermark && !previousIds.has(goal.id) &&
     counts.get(goal.teamId) === previousScores.get(goal.teamId) + 1).map(goal => goal.teamId));
}
