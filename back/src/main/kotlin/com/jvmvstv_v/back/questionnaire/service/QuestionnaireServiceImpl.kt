package com.jvmvstv_v.back.questionnaire.service

import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.common.CurrentUser
import com.jvmvstv_v.back.questionnaire.model.QuestionnaireKind
import com.jvmvstv_v.back.questionnaire.model.QuestionnaireVersion
import com.jvmvstv_v.back.questionnaire.model.SaveQuestionnaireResponseInput
import com.jvmvstv_v.back.questionnaire.model.SaveQuestionnaireTemplateInput
import com.jvmvstv_v.back.questionnaire.model.UserQuestionnaireResponse
import com.jvmvstv_v.back.questionnaire.repository.QuestionnaireRepository
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import java.util.UUID

@Service
class QuestionnaireServiceImpl(
    private val questionnaireRepository: QuestionnaireRepository,
    private val answersValidator: QuestionnaireAnswersValidator,
) : QuestionnaireService {
    private val logger = LoggerFactory.getLogger(QuestionnaireServiceImpl::class.java)

    override fun activeQuestionnaire(kind: QuestionnaireKind): QuestionnaireVersion? =
        questionnaireRepository.findActiveVersion(kind)

    override fun questionnaireVersion(id: Int): QuestionnaireVersion? =
        questionnaireRepository.findVersionById(id)

    override fun allVersions(kind: QuestionnaireKind): List<QuestionnaireVersion> {
        CurrentUser.requireModerator()
        return questionnaireRepository.findAllVersions(kind)
    }

    override fun myResponse(questionnaireVersionId: Int): UserQuestionnaireResponse? =
        questionnaireRepository.findResponse(CurrentUser.id, questionnaireVersionId)

    override fun response(userId: UUID, questionnaireVersionId: Int): UserQuestionnaireResponse? =
        questionnaireRepository.findResponse(userId, questionnaireVersionId)

    override fun saveResponse(input: SaveQuestionnaireResponseInput): UserQuestionnaireResponse {
        val version = questionnaireRepository.findVersionById(input.questionnaireVersionId)
            ?: throw AuthException("Questionnaire not found")
        if (!version.isActive) {
            throw AuthException("This questionnaire version is no longer active. Reload to answer the current one.")
        }
        answersValidator.validate(version.definition, input.answers)
        val saved = questionnaireRepository.saveResponse(CurrentUser.id, input)
            ?: throw AuthException("Your answers were changed in another window. Reload to continue from the latest answers.")
        logger.info("User {} saved questionnaire response {}", CurrentUser.id, saved.id)
        return saved
    }

    override fun submitResponse(id: UUID): UserQuestionnaireResponse {
        val submitted = questionnaireRepository.submitResponse(id, CurrentUser.id)
            ?: throw AuthException("Questionnaire response not found")
        logger.info("User {} submitted questionnaire response {}", CurrentUser.id, id)
        return submitted
    }

    override fun saveTemplate(input: SaveQuestionnaireTemplateInput): QuestionnaireVersion {
        CurrentUser.requireModerator()
        val version = try {
            questionnaireRepository.saveTemplate(input.kind, input.definition, input.baseVersion, input.activate)
        } catch (ex: DuplicateKeyException) {
            null
        } ?: throw AuthException(
            "This questionnaire was changed by someone else since v${input.baseVersion}. Reload and edit the latest version.",
        )
        logger.info("Moderator {} saved a new {} questionnaire template (version {})", CurrentUser.id, input.kind, version.id)
        return version
    }

    override fun activateVersion(id: Int): QuestionnaireVersion {
        CurrentUser.requireModerator()
        val version = questionnaireRepository.activateVersion(id) ?: throw AuthException("Questionnaire version not found")
        logger.info("Moderator {} activated {} questionnaire version {}", CurrentUser.id, version.kind, version.id)
        return version
    }
}
