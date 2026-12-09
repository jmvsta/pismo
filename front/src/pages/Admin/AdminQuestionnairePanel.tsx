import { useEffect, useState } from 'react'
import { questionnaireService } from '../../services/questionnaire/index.ts'
import type { QuestionnaireKind, QuestionnaireVersion } from '../../services/questionnaire/index.ts'
import type {
  QuestionnaireDefinition,
  QuestionnaireOptionDef,
  QuestionnaireQuestionDef,
  QuestionnaireQuestionType,
  QuestionnaireSectionDef,
} from '../../store/questionnaireDefinition.ts'

const KINDS: QuestionnaireKind[] = ['REGISTRATION', 'EXPERIENCE']
const QUESTION_TYPES: QuestionnaireQuestionType[] = ['single', 'single_or_free', 'multi']

type PanelStatus = 'idle' | 'loading' | 'ready' | 'error'

const KIND_USAGE: Record<QuestionnaireKind, string> = {
  REGISTRATION: 'new users fill in during registration',
  EXPERIENCE: 'users fill in for the experience questionnaire',
}

function emptyDefinition(): QuestionnaireDefinition {
  return { version: 1, sections: [], questions: [] }
}

function validateDefinition(definition: QuestionnaireDefinition): string | null {
  const codes = definition.sections.map((section) => section.code.trim())
  if (codes.some((code) => code === '')) return 'Every category needs a code.'
  const duplicate = codes.find((code, i) => codes.indexOf(code) !== i)
  if (duplicate) return `Category code "${duplicate}" is used more than once.`
  const known = new Set(definition.sections.map((section) => section.code))
  const orphan = definition.questions.find((question) => !known.has(question.section))
  if (orphan) {
    const name = orphan.key || `#${definition.questions.indexOf(orphan) + 1}`
    return `Question ${name} has no category — pick one before saving.`
  }
  return null
}

function AdminQuestionnairePanel() {
  const [kind, setKind] = useState<QuestionnaireKind>('REGISTRATION')
  const [versions, setVersions] = useState<QuestionnaireVersion[]>([])
  const [status, setStatus] = useState<PanelStatus>('idle')
  const [error, setError] = useState<string | null>(null)
  const [editing, setEditing] = useState<QuestionnaireDefinition | null>(null)
  const [editingSourceVersion, setEditingSourceVersion] = useState<number | null>(null)
  const [activateOnSave, setActivateOnSave] = useState(true)
  const [baseVersion, setBaseVersion] = useState(0)
  const [saving, setSaving] = useState(false)
  const [activatingId, setActivatingId] = useState<string | null>(null)

  const loadVersions = (k: QuestionnaireKind) => {
    questionnaireService
      .questionnaireVersions(k)
      .then((data) => {
        setVersions(data)
        setStatus('ready')
        setError(null)
      })
      .catch((err) => {
        setError(err instanceof Error ? err.message : 'Failed to load questionnaire versions.')
        setStatus('error')
      })
  }

  const handleKindChange = (k: QuestionnaireKind) => {
    setEditing(null)
    setKind(k)
  }

  const startEditing = (definition: QuestionnaireDefinition, sourceVersion: number | null) => {
    setBaseVersion(versions.reduce((latest, version) => Math.max(latest, version.version), 0))
    setEditing(definition)
    setError(null)
    setEditingSourceVersion(sourceVersion)
    setActivateOnSave(true)
  }

  const handleActivate = async (version: QuestionnaireVersion) => {
    setActivatingId(version.id)
    setError(null)
    try {
      await questionnaireService.activateQuestionnaireVersion(version.id)
      loadVersions(kind)
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to switch the active version.')
    } finally {
      setActivatingId(null)
    }
  }

  useEffect(() => {
    loadVersions(kind)
  }, [kind])

  const addSection = () => {
    setEditing((current) => current && { ...current, sections: [...current.sections, { code: '', title: '' }] })
  }

  const updateSection = (index: number, patch: Partial<QuestionnaireSectionDef>) => {
    setEditing((current) => {
      if (!current) return current
      const oldCode = current.sections[index].code
      const newCode = patch.code
      // Carry questions along when a category code is renamed — but only if the old code
      // identified this category alone, otherwise we'd move another category's questions too.
      const renames =
        newCode !== undefined &&
        newCode !== oldCode &&
        oldCode !== '' &&
        current.sections.filter((section) => section.code === oldCode).length === 1
      return {
        ...current,
        sections: current.sections.map((section, i) => (i === index ? { ...section, ...patch } : section)),
        questions: renames
          ? current.questions.map((question) =>
              question.section === oldCode ? { ...question, section: newCode } : question,
            )
          : current.questions,
      }
    })
  }

  const removeSection = (index: number) => {
    setEditing((current) => {
      if (!current) return current
      const removed = current.sections[index]
      const stillUsed = current.sections.some((section, i) => i !== index && section.code === removed.code)
      return {
        ...current,
        sections: current.sections.filter((_, i) => i !== index),
        // Unassign rather than delete: the admin picks a new category, and save validation
        // blocks the template until they do.
        questions: stillUsed
          ? current.questions
          : current.questions.map((question) =>
              question.section === removed.code ? { ...question, section: '' } : question,
            ),
      }
    })
  }

  const addQuestion = () => {
    setEditing(
      (current) =>
        current && {
          ...current,
          questions: [
            ...current.questions,
            {
              key: '',
              type: 'single',
              section: current.sections.find((section) => section.code)?.code ?? '',
              text: '',
              options: [],
            },
          ],
        },
    )
  }

  const updateQuestion = (index: number, patch: Partial<QuestionnaireQuestionDef>) => {
    setEditing(
      (current) =>
        current && {
          ...current,
          questions: current.questions.map((question, i) => (i === index ? { ...question, ...patch } : question)),
        },
    )
  }

  const removeQuestion = (index: number) => {
    setEditing(
      (current) => current && { ...current, questions: current.questions.filter((_, i) => i !== index) },
    )
  }

  const addOption = (questionIndex: number) => {
    setEditing(
      (current) =>
        current && {
          ...current,
          questions: current.questions.map((question, i) =>
            i === questionIndex ? { ...question, options: [...question.options, { key: '', text: '' }] } : question,
          ),
        },
    )
  }

  const updateOption = (questionIndex: number, optionIndex: number, patch: Partial<QuestionnaireOptionDef>) => {
    setEditing(
      (current) =>
        current && {
          ...current,
          questions: current.questions.map((question, i) =>
            i === questionIndex
              ? {
                  ...question,
                  options: question.options.map((option, oi) => (oi === optionIndex ? { ...option, ...patch } : option)),
                }
              : question,
          ),
        },
    )
  }

  const removeOption = (questionIndex: number, optionIndex: number) => {
    setEditing(
      (current) =>
        current && {
          ...current,
          questions: current.questions.map((question, i) =>
            i === questionIndex
              ? { ...question, options: question.options.filter((_, oi) => oi !== optionIndex) }
              : question,
          ),
        },
    )
  }

  const handleSave = async () => {
    if (!editing) return
    const validationError = validateDefinition(editing)
    if (validationError) {
      setError(validationError)
      return
    }
    setSaving(true)
    setError(null)
    try {
      await questionnaireService.saveQuestionnaireTemplate({
        kind,
        definition: JSON.stringify(editing),
        baseVersion,
        activate: activateOnSave,
      })
      setEditing(null)
      loadVersions(kind)
    } catch (err) {
      setError(err instanceof Error ? err.message : 'Failed to save the template.')
    } finally {
      setSaving(false)
    }
  }

  return (
    <div>
      <div className="admin-questionnaire-toolbar">
        <div className="seg">
          {KINDS.map((k) => (
            <label key={k} className="seg-opt">
              <input type="radio" checked={kind === k} onChange={() => handleKindChange(k)} />
              {k}
            </label>
          ))}
        </div>
        <button type="button" className="btn btn-secondary" onClick={() => startEditing(emptyDefinition(), null)}>
          + New template
        </button>
      </div>

      {error && !editing && <p className="text-muted admin-empty">{error}</p>}

      {!editing && (status === 'idle' || status === 'loading') && (
        <p className="text-muted admin-empty">Loading versions…</p>
      )}

      {!editing && status === 'ready' && (
        <p className="text-muted text-sm admin-questionnaire-hint">
          The version marked <strong>In use</strong> is the one {KIND_USAGE[kind]}. Only one version can be in use at
          a time — pick another with <strong>Use this version</strong>.
        </p>
      )}

      {!editing && status === 'ready' && (
        <div className="table-scroll">
          <table className="table">
            <thead>
              <tr>
                <th>Version</th>
                <th>Status</th>
                <th>Created</th>
                <th></th>
              </tr>
            </thead>
            <tbody>
              {versions.map((version) => (
                <tr key={version.id}>
                  <td>v{version.version}</td>
                  <td>
                    <span className={version.isActive ? 'tag tag-accent' : 'tag tag-neutral'}>
                      {version.isActive ? 'In use' : 'Not in use'}
                    </span>
                  </td>
                  <td className="text-muted">{new Date(version.createdAt).toLocaleDateString()}</td>
                  <td className="admin-editor-row">
                    <button
                      type="button"
                      className="btn btn-secondary"
                      onClick={() =>
                        startEditing(JSON.parse(version.definition) as QuestionnaireDefinition, version.version)
                      }
                    >
                      Edit
                    </button>
                    {!version.isActive && (
                      <button
                        type="button"
                        className="btn btn-ghost"
                        disabled={activatingId !== null}
                        onClick={() => handleActivate(version)}
                      >
                        {activatingId === version.id ? 'Switching…' : 'Use this version'}
                      </button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      {editing && (
        <div className="admin-questionnaire-editor">
          <p className="text-muted text-sm">
            {editingSourceVersion === null
              ? 'New template from scratch.'
              : `Editing a copy of v${editingSourceVersion}. Saving creates a new version; v${editingSourceVersion} stays unchanged.`}
          </p>
          <h5>Categories</h5>
          {editing.sections.map((section, index) => (
            <div key={index} className="admin-editor-row">
              <input
                className="input"
                placeholder="code"
                value={section.code}
                onChange={(e) => updateSection(index, { code: e.target.value })}
              />
              <input
                className="input"
                placeholder="title"
                value={section.title}
                onChange={(e) => updateSection(index, { title: e.target.value })}
              />
              <button type="button" className="btn btn-icon btn-ghost" onClick={() => removeSection(index)}>
                −
              </button>
            </div>
          ))}
          <button type="button" className="btn btn-secondary" onClick={addSection}>
            + Category
          </button>

          <h5>Questions</h5>
          {editing.questions.map((question, qIndex) => (
            <div key={qIndex} className="admin-question-block">
              <div className="admin-editor-row">
                <input
                  className="input"
                  placeholder="key"
                  value={question.key}
                  onChange={(e) => updateQuestion(qIndex, { key: e.target.value })}
                />
                <select
                  className="input"
                  value={question.section}
                  onChange={(e) => updateQuestion(qIndex, { section: e.target.value })}
                >
                  <option value="" disabled>
                    — category —
                  </option>
                  {editing.sections.map((section, sIndex) =>
                    section.code ? (
                      <option key={sIndex} value={section.code}>
                        {section.code}
                      </option>
                    ) : null,
                  )}
                </select>
                <select
                  className="input"
                  value={question.type}
                  onChange={(e) =>
                    updateQuestion(qIndex, { type: e.target.value as QuestionnaireQuestionType })
                  }
                >
                  {QUESTION_TYPES.map((type) => (
                    <option key={type} value={type}>
                      {type}
                    </option>
                  ))}
                </select>
                <button type="button" className="btn btn-icon btn-ghost" onClick={() => removeQuestion(qIndex)}>
                  −
                </button>
              </div>
              <input
                className="input"
                placeholder="question text"
                value={question.text}
                onChange={(e) => updateQuestion(qIndex, { text: e.target.value })}
              />

              <div className="admin-options-list">
                {question.options.map((option, oIndex) => (
                  <div key={oIndex} className="admin-editor-row">
                    <input
                      className="input"
                      placeholder="option key"
                      value={option.key}
                      onChange={(e) => updateOption(qIndex, oIndex, { key: e.target.value })}
                    />
                    <input
                      className="input"
                      placeholder="option text"
                      value={option.text}
                      onChange={(e) => updateOption(qIndex, oIndex, { text: e.target.value })}
                    />
                    <button
                      type="button"
                      className="btn btn-icon btn-ghost"
                      onClick={() => removeOption(qIndex, oIndex)}
                    >
                      −
                    </button>
                  </div>
                ))}
                <button type="button" className="btn btn-ghost" onClick={() => addOption(qIndex)}>
                  + Option
                </button>
              </div>
            </div>
          ))}
          <button type="button" className="btn btn-secondary" onClick={addQuestion}>
            + Question
          </button>

          {error && <p className="text-muted">{error}</p>}
          <div className="admin-editor-actions">
            <label className="admin-activate-toggle">
              <input type="checkbox" checked={activateOnSave} onChange={(e) => setActivateOnSave(e.target.checked)} />
              Use this version right away
            </label>
            <button
              type="button"
              className="btn btn-ghost"
              onClick={() => {
                setEditing(null)
                setError(null)
              }}
            >
              Cancel
            </button>
            <button type="button" className="btn btn-primary" disabled={saving} onClick={handleSave}>
              {saving ? 'Saving…' : 'Save as new version'}
            </button>
          </div>
        </div>
      )}
    </div>
  )
}

export default AdminQuestionnairePanel
