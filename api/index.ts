// Point d'entrée Vercel : une seule fonction sert tout le site (les fichiers de public/ sont servis
// directement par Vercel). Les réglages viennent des variables d'environnement du projet Vercel :
// Settings → Environment Variables (voir README, section « Mise en ligne sur Vercel »).
import app from '../src/index'
import type { FirebaseEnv } from '../src/firebase'

// Proche de la base Firebase (europe-west1, Belgique)
export const config = { runtime: 'edge', regions: ['cdg1'] }

const KEYS = [
  'FIREBASE_PROJECT_ID', 'FIREBASE_API_KEY', 'FIREBASE_STORAGE_BUCKET',
  'FIREBASE_AUTH_EMULATOR_HOST', 'FIRESTORE_EMULATOR_HOST', 'FIREBASE_STORAGE_EMULATOR_HOST',
] as const

function readEnv(): FirebaseEnv {
  const src: Record<string, string | undefined> = (globalThis as any).process?.env ?? {}
  const env: Record<string, string> = {}
  for (const k of KEYS) if (src[k]) env[k] = String(src[k]).trim()
  return env as FirebaseEnv
}

export default function handler(request: Request): Response | Promise<Response> {
  const env = readEnv()
  if (!env.FIREBASE_PROJECT_ID || !env.FIREBASE_API_KEY) {
    return new Response(
      '<!DOCTYPE html><meta charset="utf-8"><title>Configuration manquante</title>' +
      '<p style="font:16px system-ui;max-width:560px;margin:60px auto">⚙️ Le site n\'est pas encore relié à Firebase. ' +
      'Dans Vercel → Settings → Environment Variables, ajoutez <b>FIREBASE_PROJECT_ID</b>, <b>FIREBASE_API_KEY</b> ' +
      'et <b>FIREBASE_STORAGE_BUCKET</b>, puis redéployez.</p>',
      { status: 503, headers: { 'Content-Type': 'text/html; charset=utf-8' } })
  }
  return app.fetch(request, env)
}
