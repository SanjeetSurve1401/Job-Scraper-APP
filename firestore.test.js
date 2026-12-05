const { describe, it, before, after, beforeEach } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const {
  initializeTestEnvironment,
  assertSucceeds,
  assertFails,
} = require("@firebase/rules-unit-testing");

const PROJECT_ID = "demo-no-project";
const RULES_PATH = "firestore.rules";

let testEnv;

function nowDate() {
  return new Date(Date.now() - 1000);
}

function futureDate() {
  return new Date(Date.now() + 3600 * 1000);
}

function validUserProfile(uid) {
  const ts = nowDate();
  return {
    userId: uid,
    displayName: "Alex Rivera",
    email: "alex@example.com",
    photoUrl: "https://example.com/avatar.png",
    preferredRole: "Senior Android Engineer",
    preferredLocation: "Remote",
    preferredExperience: "3-5 years",
    preferredProvider: "GEMINI",
    preferredModel: "gemini-3.8-flash",
    darkThemePreference: "SYSTEM",
    createdAt: ts,
    updatedAt: ts,
  };
}

function validSavedJob(uid, dedupKey = "sha256_job_001") {
  const ts = nowDate();
  return {
    userId: uid,
    dedupKey,
    externalId: "ext_12345",
    title: "Staff Android Engineer",
    company: "Acme Labs",
    location: "Bengaluru, India",
    experienceRequired: "5+ years",
    salary: "$140k - $170k",
    aboutJob: "Build Jetpack Compose and Kotlin apps at scale.",
    url: "https://example.com/jobs/12345",
    sources: ["LinkedIn", "Glassdoor"],
    matchScore: 9,
    matchExplanation: "Strong Kotlin and Jetpack Compose alignment.",
    recommended: true,
    cvHashAtEval: "abc123def456",
    inputTokens: 450,
    outputTokens: 120,
    costUsd: 0.0012,
    verifiedPassed: true,
    verificationNote: "Passed listing checks",
    createdAt: ts,
    updatedAt: ts,
  };
}

function validCvProfile(uid, cvHash = "cvhash_001") {
  const ts = nowDate();
  return {
    userId: uid,
    label: "Master Android CV",
    rawText: "Experienced Android Engineer specializing in Kotlin, Compose, and Coroutines.",
    fullName: "Alex Rivera",
    email: "alex@example.com",
    phone: "+1 555-0100",
    linkedinUrl: "https://linkedin.com/in/alex",
    githubUrl: "https://github.com/alex",
    location: "Remote",
    headline: "Senior Android Engineer",
    educationSummary: "B.S. Computer Science",
    certificationsSummary: "Associate Android Developer",
    active: true,
    cvHash,
    createdAt: ts,
    updatedAt: ts,
  };
}

describe("JobPulse Firestore Security Rules", () => {
  before(async () => {
    const [host, portStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
    testEnv = await initializeTestEnvironment({
      projectId: PROJECT_ID,
      firestore: {
        host,
        port: Number(portStr),
        rules: fs.readFileSync(RULES_PATH, "utf8"),
      },
    });
  });

  after(async () => {
    if (testEnv) {
      await testEnv.cleanup();
    }
  });

  beforeEach(async () => {
    await testEnv.clearFirestore();
  });

  describe("Default deny & unauthenticated isolation", () => {
    it("denies unauthenticated reads and writes across all collections", async () => {
      const unauthDb = testEnv.unauthenticatedContext().firestore();
      await assertFails(unauthDb.doc("users/alice").get());
      await assertFails(unauthDb.doc("users/alice").set(validUserProfile("alice")));
      await assertFails(unauthDb.collection("users/alice/jobs").get());
      await assertFails(unauthDb.doc("users/alice/jobs/job1").set(validSavedJob("alice")));
      await assertFails(unauthDb.collection("users/alice/cvProfiles").get());
      await assertFails(unauthDb.doc("otherCollection/doc1").set({ foo: "bar" }));
    });
  });

  describe("User profile (/users/{userId})", () => {
    it("allows owner to create, read, update preferences, and delete own profile", async () => {
      const aliceDb = testEnv.authenticatedContext("alice").firestore();
      const ref = aliceDb.doc("users/alice");

      await assertSucceeds(ref.set(validUserProfile("alice")));
      await assertSucceeds(ref.get());
      await assertSucceeds(
        ref.update({
          darkThemePreference: "DARK",
          preferredProvider: "GEMINI",
          preferredModel: "gemini-3.8-flash",
          updatedAt: nowDate(),
        })
      );
      await assertSucceeds(ref.delete());
    });

    it("denies listing /users collection and cross-user access", async () => {
      await testEnv.withSecurityRulesDisabled(async (ctx) => {
        await ctx.firestore().doc("users/alice").set(validUserProfile("alice"));
      });

      const aliceDb = testEnv.authenticatedContext("alice").firestore();
      const bobDb = testEnv.authenticatedContext("bob").firestore();

      await assertFails(aliceDb.collection("users").get());
      await assertFails(bobDb.doc("users/alice").get());
      await assertFails(bobDb.doc("users/alice").update({ displayName: "Hacked", updatedAt: nowDate() }));
      await assertFails(bobDb.doc("users/alice").delete());
    });

    it("rejects immutable field tampering, ghost fields, invalid theme enum, and future timestamps", async () => {
      const aliceDb = testEnv.authenticatedContext("alice").firestore();
      const ref = aliceDb.doc("users/alice");

      await assertFails(ref.set({ ...validUserProfile("alice"), isAdmin: true }));
      await assertFails(ref.set({ ...validUserProfile("alice"), darkThemePreference: "NEON" }));
      await assertFails(ref.set({ ...validUserProfile("alice"), createdAt: futureDate() }));

      await assertSucceeds(ref.set(validUserProfile("alice")));
      await assertFails(ref.update({ userId: "bob", updatedAt: nowDate() }));
      await assertFails(ref.update({ createdAt: nowDate(), updatedAt: nowDate() }));
    });
  });

  describe("Saved jobs (/users/{userId}/jobs/{jobId})", () => {
    it("allows owner CRUD, ordered list query, and Kotlin partial updates", async () => {
      const aliceDb = testEnv.authenticatedContext("alice").firestore();
      const jobRef = aliceDb.doc("users/alice/jobs/sha256_job_001");

      await assertSucceeds(jobRef.set(validSavedJob("alice", "sha256_job_001")));
      await assertSucceeds(jobRef.get());
      await assertSucceeds(
        aliceDb.collection("users/alice/jobs").orderBy("updatedAt", "desc").get()
      );

      // Partial JD update matching FirestoreUserRepository.updateJobDescription
      await assertSucceeds(
        jobRef.update({
          aboutJob: "Updated full job description with Kubernetes and Jetpack Compose.",
          updatedAt: nowDate(),
        })
      );

      // Partial tailored kit update matching FirestoreUserRepository.updateJobTailoredInfo
      await assertSucceeds(
        jobRef.update({
          tailoredDirPath: "/data/user/0/app/files/bundles/acme",
          atsScore: 92,
          inputTokens: 1200,
          outputTokens: 600,
          costUsd: 0.0045,
          updatedAt: nowDate(),
        })
      );

      await assertSucceeds(jobRef.delete());
    });

    it("denies cross-user reads/writes and invalid job payloads", async () => {
      await testEnv.withSecurityRulesDisabled(async (ctx) => {
        await ctx.firestore().doc("users/alice/jobs/job1").set(validSavedJob("alice", "job1"));
      });

      const aliceDb = testEnv.authenticatedContext("alice").firestore();
      const bobDb = testEnv.authenticatedContext("bob").firestore();

      await assertFails(bobDb.doc("users/alice/jobs/job1").get());
      await assertFails(bobDb.collection("users/alice/jobs").get());
      await assertFails(bobDb.doc("users/alice/jobs/job2").set(validSavedJob("bob", "job2")));

      // Validation edge cases
      await assertFails(
        aliceDb.doc("users/alice/jobs/bad1").set({ ...validSavedJob("alice", "bad1"), matchScore: 99 })
      );
      await assertFails(
        aliceDb.doc("users/alice/jobs/bad2").set({ ...validSavedJob("alice", "bad2"), title: "" })
      );
      await assertFails(
        aliceDb.doc("users/alice/jobs/bad3").set({ ...validSavedJob("alice", "bad3"), ghostField: "x" })
      );
      await assertFails(
        aliceDb.doc("users/alice/jobs/job1").update({ dedupKey: "tampered", updatedAt: nowDate() })
      );
    });
  });

  describe("CV profiles (/users/{userId}/cvProfiles/{cvId})", () => {
    it("allows owner CRUD, ordered list query, and active flag toggle", async () => {
      const aliceDb = testEnv.authenticatedContext("alice").firestore();
      const cvRef = aliceDb.doc("users/alice/cvProfiles/cv_cvhash_001");

      await assertSucceeds(cvRef.set(validCvProfile("alice", "cvhash_001")));
      await assertSucceeds(cvRef.get());
      await assertSucceeds(
        aliceDb.collection("users/alice/cvProfiles").orderBy("updatedAt", "desc").get()
      );
      await assertSucceeds(
        cvRef.update({
          active: false,
          updatedAt: nowDate(),
        })
      );
      await assertSucceeds(cvRef.delete());
    });

    it("denies cross-user access, oversized fields, and ghost fields on CV profiles", async () => {
      await testEnv.withSecurityRulesDisabled(async (ctx) => {
        await ctx.firestore().doc("users/alice/cvProfiles/cv_1").set(validCvProfile("alice", "h1"));
      });

      const aliceDb = testEnv.authenticatedContext("alice").firestore();
      const bobDb = testEnv.authenticatedContext("bob").firestore();

      await assertFails(bobDb.doc("users/alice/cvProfiles/cv_1").get());
      await assertFails(bobDb.collection("users/alice/cvProfiles").get());
      await assertFails(
        aliceDb.doc("users/alice/cvProfiles/cv_bad").set({
          ...validCvProfile("alice", "h2"),
          label: "x".repeat(150),
        })
      );
      await assertFails(
        aliceDb.doc("users/alice/cvProfiles/cv_1").update({
          userId: "bob",
          updatedAt: nowDate(),
        })
      );
    });
  });
});
