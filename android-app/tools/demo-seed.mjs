// Données de démonstration pour les captures d'écran (émulateurs Firebase uniquement).
// Utilisation : FIRESTORE_EMULATOR_HOST=127.0.0.1:8080 FIREBASE_AUTH_EMULATOR_HOST=127.0.0.1:9099 node demo-seed.mjs <projectId>
import { initializeApp } from 'firebase-admin/app';
import { getAuth } from 'firebase-admin/auth';
import { getFirestore, Timestamp, FieldValue } from 'firebase-admin/firestore';

if (!process.env.FIRESTORE_EMULATOR_HOST) { console.error('Refus : uniquement sur l\'émulateur'); process.exit(1); }
initializeApp({ projectId: process.argv[2] });
const auth = getAuth(), db = getFirestore();
const now = Date.now(), ago = (min) => Timestamp.fromMillis(now - min * 60000), inH = (h) => Timestamp.fromMillis(now + h * 3600000);
const norm = (s) => s.toLowerCase().normalize('NFD').replace(/\p{Mn}+/gu, '');
const words = (t) => [...new Set(norm(t).split(/[^a-z0-9]+/).filter((w) => w.length >= 2))].slice(0, 40);
const keys = (name, user) => [...new Set([...words(name).slice(0, 4).flatMap((w) => [...Array(Math.min(w.length, 12) - 1)].map((_, i) => w.slice(0, i + 2))), user])];

const people = [
  ['aminata', 'Aminata Diallo', 'aminata'], ['mamadou', 'Mamadou Bah', 'mamadou.bah'],
  ['fatou', 'Fatoumata Camara', 'fatou'], ['ibrahima', 'Ibrahima Sow', 'ibra.sow'], ['kadiatou', 'Kadiatou Barry', 'kadi'],
];
for (const [uid, name, user] of people) {
  await auth.createUser({ uid, email: `${uid}@demo.socialfeed`, password: 'demo1234', displayName: name });
  await db.doc(`users/${uid}`).set({ uid, username: user, displayName: name, bio: '', avatarUrl: '', coverUrl: '',
    postsCount: 0, nameKeys: keys(name, user), createdAt: ago(60 * 24 * 30) });
}
const nameOf = Object.fromEntries(people.map(([u, n]) => [u, n]));
const userOf = Object.fromEntries(people.map(([u, , n]) => [u, n]));
// Aminata suit Mamadou et Fatou
for (const o of ['mamadou', 'fatou']) {
  await db.doc(`users/aminata/following/${o}`).set({ userId: o, at: ago(5000) });
  await db.doc(`users/${o}/followers/aminata`).set({ userId: 'aminata', at: ago(5000) });
}
await db.doc('users/mamadou/following/aminata').set({ userId: 'aminata', at: ago(3000) });
await db.doc('users/aminata/followers/mamadou').set({ userId: 'mamadou', at: ago(3000) });

const post = async (id, uid, content, min, extra = {}, likes = 0, comments = 0) =>
  db.doc(`posts/${id}`).set({ userId: uid, username: userOf[uid], displayName: nameOf[uid], userAvatarUrl: '', content,
    imageUrl: '', imagePath: '', hasPhoto: false, keywords: words(content + ' ' + (extra.eventTitle || '') + ' ' + (extra.eventPlace || '')),
    likesCount: likes, commentsCount: comments, createdAt: ago(min), ...extra });

await post('p_event', 'ibrahima', 'Venez nombreux, on compte sur vous ! ⚽', 25,
  { kind: 'event', eventTitle: 'Match de foot entre quartiers', eventAt: inH(30), eventPlace: 'Stade de Kaloum, Conakry' }, 12, 3);
await post('p_poll', 'fatou', 'Quel jour pour la réunion de l\'association ?', 50,
  { kind: 'poll', pollOptions: ['Samedi matin', 'Samedi après-midi', 'Dimanche'] }, 8, 1);
await post('p_text', 'mamadou', 'Ensemble, construisons une communauté solidaire. Merci à tous pour votre soutien cette semaine ! 🙏', 90, {}, 24, 4);
// Relais TURN des tests (coturn sur l'ordinateur hôte, joignable depuis l'émulateur en 10.0.2.2) : relais obligatoire
await db.doc('config/turn').set({ iceServers: [{ urls: ['turn:10.0.2.2:3478?transport=udp'], username: 'demo', credential: 'demo1234' }], relayOnly: true });
// Serveur des notifications local (tools/push-local.mjs) et téléphones de démonstration
await db.doc('config/push').set({ url: 'http://10.0.2.2:8787' });
for (const u of ['mamadou', 'aminata']) await db.doc(`users/${u}/devices/tok-${u}`).set({ token: `tok-${u}`, platform: 'android' });

// Publication à 4 photos (grille et visionneuse)
{
  const { readFileSync } = await import('node:fs');
  const dir = new URL('./demo-photos/', import.meta.url);
  await post('p_photos', 'kadiatou', 'Belle journée à Conakry avec la famille 📸', 120, { hasPhoto: true, photoCount: 4 }, 9, 2);
  for (let i = 1; i <= 4; i++) {
    const data = 'data:image/jpeg;base64,' + readFileSync(new URL(`photo${i}.jpg`, dir)).toString('base64');
    await db.doc(`posts/p_photos/media/${i === 1 ? 'photo' : 'photo' + i}`).set({ data, userId: 'kadiatou' });
  }
}
await post('p_mine', 'aminata', 'Bonne journée à toute la famille SocialFeed ☀️', 180, {}, 5, 0);

const votes = { mamadou: 0, ibrahima: 0, kadiatou: 2, aminata: 0 };
for (const [u, o] of Object.entries(votes)) await db.doc(`posts/p_poll/votes/${u}`).set({ option: o, at: ago(20) });
for (const u of ['mamadou', 'fatou', 'kadiatou']) await db.doc(`posts/p_event/going/${u}`).set({ name: nameOf[u], at: ago(10) });
for (const u of ['fatou', 'ibrahima', 'kadiatou', 'aminata']) await db.doc(`posts/p_text/likes/${u}`).set({ userId: u, username: userOf[u], displayName: nameOf[u], postOwnerId: 'mamadou', createdAt: ago(30) });
for (const u of ['mamadou', 'fatou']) await db.doc(`posts/p_mine/likes/${u}`).set({ userId: u, username: userOf[u], displayName: nameOf[u], postOwnerId: 'aminata', createdAt: ago(40) });

const comment = (pid, id, uid, content, min, owner, parent = '', to = '') =>
  db.doc(`posts/${pid}/comments/${id}`).set({ userId: uid, username: userOf[uid], displayName: nameOf[uid], userAvatarUrl: '',
    content, postOwnerId: owner, createdAt: ago(min), ...(parent ? { parentId: parent, replyToName: to } : {}) });
await comment('p_text', 'c1', 'fatou', 'Bravo Mamadou, très belle initiative !', 80, 'mamadou');
await comment('p_text', 'c2', 'mamadou', 'Merci Fatou, c\'est grâce à vous tous 🙏', 75, 'mamadou', 'c1', 'Fatoumata Camara');
await comment('p_text', 'c3', 'kadiatou', 'Je suis partante pour la prochaine fois', 60, 'mamadou', 'c1', 'Mamadou Bah');
await comment('p_text', 'c4', 'ibrahima', 'On organise quand la prochaine collecte ?', 40, 'mamadou');
await comment('p_mine', 'c5', 'mamadou', 'Bonne journée à toi aussi Aminata !', 100, 'aminata');

const story = (id, uid, text, color, min) => db.doc(`stories/${id}`).set({ userId: uid, name: nameOf[uid], kind: 'text',
  text, color, createdAt: ago(min), expiresAt: Timestamp.fromMillis(now - min * 60000 + 24 * 3600000) });
await story('s1', 'mamadou', 'Belle journée à tous ! 🌞', 0, 30);
await story('s2', 'fatou', 'Réunion de l\'association samedi à 10h 📢', 2, 120);
await story('s3', 'kadiatou', 'Nouvelle semaine, nouveaux objectifs 💪', 5, 300);

// Groupe
const members = ['aminata', 'mamadou', 'fatou', 'ibrahima'];
const last = { text: 'Rendez-vous samedi au stade ⚽', senderId: 'ibrahima', senderName: nameOf.ibrahima, system: false, at: ago(5) };
await db.doc('groups/g1').set({ name: 'Football Guinée', emoji: '⚽', description: 'Les matchs du quartier', inviteCode: 'FOOT2345',
  ownerId: 'ibrahima', adminIds: ['ibrahima'], memberIds: members, memberNames: Object.fromEntries(members.map((u) => [u, nameOf[u]])),
  onlyAdminsPost: false, isPublic: true, modIds: ['mamadou'], unread: { aminata: 2, mamadou: 0, fatou: 0, ibrahima: 0 }, lastMessage: last, createdAt: ago(9000), updatedAt: ago(5) });
await db.doc('invites/FOOT2345').set({ groupId: 'g1', name: 'Football Guinée', emoji: '⚽', createdBy: 'ibrahima' });
const msgs = [['ibrahima', 'Salut tout le monde 👋', 60], ['mamadou', 'Salut Ibrahima ! Le match est confirmé ?', 50],
  ['aminata', 'Je viendrai avec ma sœur 😊', 40], ['fatou', 'Super, on sera nombreux', 20], ['ibrahima', 'Rendez-vous samedi au stade ⚽', 5]];
for (const [i, [u, t, m]] of msgs.entries())
  await db.doc(`groups/g1/messages/m${i}`).set({ senderId: u, senderName: nameOf[u], text: t, system: false, deleted: false, createdAt: ago(m) });
const g2 = ['aminata', 'fatou', 'kadiatou'];
await db.doc('groups/g2').set({ name: 'Association des femmes', emoji: '🌍', description: '', inviteCode: 'ASSO6789', ownerId: 'fatou',
  adminIds: ['fatou'], memberIds: g2, memberNames: Object.fromEntries(g2.map((u) => [u, nameOf[u]])), onlyAdminsPost: false,
  unread: { aminata: 0, fatou: 0, kadiatou: 0 }, lastMessage: { text: 'Merci pour la réunion d\'hier', senderId: 'kadiatou',
  senderName: nameOf.kadiatou, system: false, at: ago(200) }, createdAt: ago(9000), updatedAt: ago(200) });
// Groupes publics que l'on peut découvrir
const pub = async (id, name, emoji, desc, mem, min) => db.doc(`groups/${id}`).set({ name, emoji, description: desc, inviteCode: id.toUpperCase() + '2345',
  ownerId: mem[0], adminIds: [mem[0]], modIds: [], memberIds: mem, memberNames: Object.fromEntries(mem.map((u) => [u, nameOf[u]])),
  onlyAdminsPost: false, isPublic: true, unread: Object.fromEntries(mem.map((u) => [u, 0])),
  lastMessage: { text: 'Bienvenue à tous !', senderId: mem[0], senderName: nameOf[mem[0]], system: false, at: ago(min) }, createdAt: ago(9000), updatedAt: ago(min) });
await pub('etud', 'Étudiants de Conakry', '🎓', 'Entraide, cours et bons plans pour les étudiants', ['kadiatou', 'ibrahima', 'mamadou'], 15);
await pub('cuis', 'Cuisine guinéenne', '🍲', 'Recettes de chez nous : riz gras, fouti, sauce feuille…', ['fatou', 'kadiatou'], 90);
// Tournoi 5×5 organisé par Aminata : Kaloum FC (5 joueurs, à valider) et Dixinn Stars (invite Aminata)
await db.doc('tournaments/t5x5').set({ name: 'Tournoi 5×5 des quartiers', place: 'Terrain de Kaloum, Conakry', startAt: inH(240), regDeadline: inH(120),
  status: 'inscriptions', ownerId: 'aminata', organizerIds: ['aminata'], refereeIds: [], minPlayers: 5, maxPlayers: 10, createdAt: ago(600) });
const k5 = ['mamadou', 'ibrahima', 'kadiatou', 'fatou_k', 'ousmane'];
const kNames = { mamadou: 'Mamadou Bah', ibrahima: 'Ibrahima Sow', kadiatou: 'Kadiatou Barry', fatou_k: 'Fatou Keïta', ousmane: 'Ousmane Diallo' };
await db.doc('tournaments/t5x5/teams/kaloum').set({ name: 'Kaloum FC', quartier: 'Kaloum', color: '#C62828', coachId: 'mamadou', coachName: 'Mamadou Bah',
  status: 'pending', playerIds: k5, invited: [], captainId: 'mamadou', createdAt: ago(300),
  players: Object.fromEntries(k5.map((u, i) => [u, { name: kNames[u], number: i + 1, pos: i === 0 ? 'gardien' : 'joueur' }])) });
for (const u of k5) await db.doc(`tournaments/t5x5/entries/${u}`).set({ teamId: 'kaloum', role: u === 'mamadou' ? 'coach' : 'player', at: ago(300) });
await db.doc('tournaments/t5x5/teams/dixinn').set({ name: 'Dixinn Stars', quartier: 'Dixinn', color: '#1565C0', coachId: 'fatou', coachName: 'Fatoumata Camara',
  status: 'pending', playerIds: ['fatou'], invited: ['aminata'], captainId: '', createdAt: ago(200),
  players: { fatou: { name: 'Fatoumata Camara', number: 10, pos: 'joueur' } } });
await db.doc('tournaments/t5x5/entries/fatou').set({ teamId: 'dixinn', role: 'coach', at: ago(200) });
// Deux autres équipes déjà validées (comptes de démonstration fictifs), et Aminata administratrice de l'appli
for (const [id, name, q, color] of [['matam', 'Matam United', 'Matam', '#F9A825'], ['ratoma', 'Ratoma City', 'Ratoma', '#6A1B9A']]) {
  const ids = [1, 2, 3, 4, 5].map((i) => `${id}_j${i}`);
  await db.doc(`tournaments/t5x5/teams/${id}`).set({ name, quartier: q, color, coachId: ids[0], coachName: `Coach ${q}`, status: 'validated',
    playerIds: ids, invited: [], captainId: ids[0], createdAt: ago(400),
    players: Object.fromEntries(ids.map((u, i) => [u, { name: `Joueur ${i + 1} ${q}`, number: i + 1, pos: i === 0 ? 'gardien' : 'joueur' }])) });
  for (const u of ids) await db.doc(`tournaments/t5x5/entries/${u}`).set({ teamId: id, role: u === ids[0] ? 'coach' : 'player', at: ago(400) });
}
await db.doc('admins/aminata').set({ at: ago(1000) });
console.log('Données de démonstration prêtes');
