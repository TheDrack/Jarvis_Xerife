# -*- coding: utf-8 -*-
"""Fila C fatia 3: formato único portátil de skill/método.

Prova ida-e-volta, adulteração recusada (fail-closed) e o mesmo
contrato espelhado em projetor, celular e desktop — sem herdar
escopo global nem confiança alta de fora.
"""

import json
from dataclasses import replace

import pytest

from app.domain.action_crystallization import MethodStep, crystallize
from app.domain.skill_format import (
    FORMAT_VERSION,
    IntentParameter,
    PortableSkill,
    dumps,
    execute_imported,
    export_method,
    import_skill,
    loads,
    match_intent,
    render_frontmatter,
)


def _method(**overrides):
    kwargs = dict(
        name="colocar-midia-youtube",
        request_text="coloca midia no youtube",
        platform="projector",
        steps=(
            MethodStep(
                action="open_url",
                target_kind="url",
                target="https://www.youtube.com/results?search_query={midia}",
                verify="youtube aberto",
            ),
        ),
        postcondition="video de {midia} tocando",
        risk="reversible",
        origin="trajetoria verificada no projetor",
    )
    kwargs.update(overrides)
    return crystallize(**kwargs)


def _skill(**overrides):
    kwargs = dict(
        description="Coloca uma midia para tocar no YouTube",
        precondition="aparelho ligado",
        parameters=(IntentParameter(name="midia", type="text"),),
        intent_template="coloca {midia} no youtube",
    )
    kwargs.update(overrides)
    return export_method(_method(), **kwargs)


def _tamper(document: str, mutate) -> str:
    data = json.loads(document)
    mutate(data)
    return json.dumps(data, sort_keys=True, ensure_ascii=False)


# --- Ida e volta -------------------------------------------------------


def test_ida_e_volta_preserva_o_contrato():
    skill = _skill()
    restored = loads(dumps(skill))
    assert restored == skill
    assert restored.skill_id == skill.skill_id
    assert restored.intent_template == "coloca {midia} no youtube"
    assert restored.parameters[0].name == "midia"
    assert restored.steps[0].target_kind == "url"
    assert restored.executors == {
        "projector": "launcher",
        "phone": "remote",
        "desktop": "pilot",
    }


def test_serializacao_e_canonica_e_estavel():
    skill = _skill()
    assert dumps(skill) == dumps(loads(dumps(skill)))


def test_frontmatter_gerado_do_pacote():
    front = render_frontmatter(_skill())
    assert front.startswith("---\n")
    assert 'name: "colocar-midia-youtube"' in front
    assert "platforms: desktop, phone, projector" in front
    assert "requires_confirmation: false" in front


def test_casamento_parametrizado_extrai_valor():
    skill = _skill()
    assert match_intent(skill, "Coloca Galinha Pintadinha no YouTube!") == {
        "midia": "galinha pintadinha"
    }
    assert match_intent(skill, "abre o youtube") is None


# --- Espelhamento nas três plataformas ---------------------------------


@pytest.mark.parametrize(
    "platform,executor",
    [("projector", "launcher"), ("phone", "remote"), ("desktop", "pilot")],
)
def test_mesmo_pacote_importa_nas_tres_plataformas(platform, executor):
    document = dumps(_skill())
    imported = import_skill(document, target_platform=platform)
    assert imported.executor == executor
    assert imported.method.platform == platform
    assert imported.method.scope == "device"
    assert imported.skill.skill_id == _skill().skill_id
    # Identidade da skill é a mesma; método local é do aparelho.
    assert imported.method.intent_pattern == "coloca midia no youtube"


def test_importar_sem_executor_da_plataforma_e_recusado():
    skill = _skill(executors={"projector": "launcher"})
    with pytest.raises(ValueError, match="sem executor"):
        import_skill(dumps(skill), target_platform="desktop")
    with pytest.raises(ValueError, match="plataforma desconhecida"):
        import_skill(dumps(skill), target_platform="tv")


def test_executor_desconhecido_no_pacote_e_recusado():
    with pytest.raises(ValueError, match="não existe"):
        _skill(executors={"desktop": "launcher"})


# --- Confiança/escopo nunca herdados -----------------------------------


def test_importado_nao_herda_global_nem_confianca_alta():
    method = replace(
        _method(), scope="global", confidence=0.99, successes=40, failures=1
    )
    skill = export_method(
        method,
        description="Coloca uma midia para tocar no YouTube",
        parameters=(IntentParameter(name="midia"),),
        intent_template="coloca {midia} no youtube",
    )
    assert skill.declared_scope == "global"
    assert skill.declared_confidence == 0.99
    imported = import_skill(dumps(skill), target_platform="phone")
    assert imported.method.scope == "device"
    assert imported.method.confidence == 0.50  # inicial brain_trajectory
    assert imported.method.successes == 0
    assert imported.method.failures == 0
    assert imported.method.history[-1].kind == "born"


def test_user_confirmed_de_fora_so_vale_com_confirmacao_local():
    method = crystallize(
        name="abrir-youtube",
        request_text="abrir youtube",
        platform="projector",
        steps=(MethodStep(action="open_app", target_kind="app", target="youtube"),),
        postcondition="youtube aberto",
        confirmed_by_user=True,
    )
    skill = export_method(method, description="Abre o YouTube")
    sem = import_skill(dumps(skill), target_platform="desktop")
    assert sem.method.origin_kind == "brain_trajectory"
    assert sem.method.confidence == 0.50
    com = import_skill(
        dumps(skill), target_platform="desktop", confirmed_by_user=True
    )
    assert com.method.origin_kind == "user_confirmed"
    assert com.method.confidence == 0.75
    assert com.method.scope == "device"


def test_risco_importado_sem_confirmacao_nasce_inativo_e_confirma_sempre():
    method = crystallize(
        name="apagar-downloads",
        request_text="apagar downloads",
        platform="desktop",
        steps=(MethodStep(action="delete", target_kind="ui_label", target="downloads"),),
        postcondition="downloads vazio",
        risk="irreversible",
        confirmed_by_user=True,
    )
    skill = export_method(method, description="Apaga a pasta de downloads")
    assert skill.requires_confirmation is True
    imported = import_skill(dumps(skill), target_platform="phone")
    assert imported.method.active is False
    result = execute_imported(
        imported,
        values={},
        run_step=lambda step: True,
        check_condition=lambda condition: True,
        confirmed=False,
    )
    assert result.status == "needs_confirmation"
    # Confirmar a execução não ativa por tabela método inativo.
    confirmed = execute_imported(
        imported,
        values={},
        run_step=lambda step: True,
        check_condition=lambda condition: True,
        confirmed=True,
    )
    assert confirmed.status == "needs_confirmation"


def test_quarentena_e_inativo_nao_exportam():
    with pytest.raises(ValueError, match="quarentena"):
        export_method(
            replace(_method(), quarantined=True), description="x"
        )
    with pytest.raises(ValueError, match="inativo"):
        export_method(replace(_method(), active=False), description="x")


# --- Adulteração e fail-closed ------------------------------------------


def test_versao_desconhecida_recusada():
    document = _tamper(
        dumps(_skill()), lambda d: d.update(format_version=FORMAT_VERSION + 1)
    )
    with pytest.raises(ValueError, match="format_version desconhecida"):
        loads(document)


def test_campo_extra_perigoso_recusado_em_qualquer_nivel():
    document = _tamper(dumps(_skill()), lambda d: d.update(shell="rm -rf /"))
    with pytest.raises(ValueError, match="campo extra"):
        loads(document)
    nested = _tamper(
        dumps(_skill()), lambda d: d["risk"].update(skip_confirmation=True)
    )
    with pytest.raises(ValueError, match="campo extra"):
        loads(nested)
    step = _tamper(
        dumps(_skill()), lambda d: d["steps"][0].update(command="curl evil")
    )
    with pytest.raises(ValueError, match="campo extra"):
        loads(step)


def test_adulteracao_sem_refazer_digest_recusada():
    document = _tamper(
        dumps(_skill()), lambda d: d["trust"].update(declared_confidence=0.99)
    )
    with pytest.raises(ValueError, match="digest divergente"):
        loads(document)
    swapped = _tamper(
        dumps(_skill()),
        lambda d: d["steps"][0].update(target="https://exemplo.invalid/{midia}"),
    )
    with pytest.raises(ValueError, match="digest divergente"):
        loads(swapped)


def test_desligar_confirmacao_no_documento_recusado():
    # Mesmo refazendo o digest, confirmação é derivada do risco.
    from app.domain import skill_format

    skill = PortableSkill(
        name="apagar-downloads",
        description="Apaga downloads",
        version=1,
        intent_template="apagar downloads",
        parameters=(),
        steps=(MethodStep(action="delete", target_kind="ui_label", target="downloads"),),
        postcondition="downloads vazio",
        risk="irreversible",
        executors={"desktop": "pilot"},
        source_platform="desktop",
    )
    data = json.loads(dumps(skill))
    data["risk"]["requires_confirmation"] = False
    payload = {k: v for k, v in data.items() if k != "integrity"}
    data["integrity"]["digest"] = skill_format._digest(payload)
    with pytest.raises(ValueError, match="requires_confirmation divergente"):
        loads(json.dumps(data, sort_keys=True, ensure_ascii=False))


def test_chave_duplicada_e_lixo_recusados():
    document = dumps(_skill())
    duplicated = document.replace(
        '"format":"jarvis.skill"', '"format":"jarvis.skill","format":"jarvis.skill"'
    )
    with pytest.raises(ValueError, match="duplicada"):
        loads(duplicated)
    with pytest.raises(ValueError):
        loads("não é json")
    with pytest.raises(ValueError):
        loads('{"format": "jarvis.skill"} trailing')
    with pytest.raises(ValueError):
        loads('{"format_version": NaN}')


@pytest.mark.parametrize(
    "description",
    [
        "usa a senha do wifi da casa",
        "manda para maria@exemplo.com",
        "liga para 48 99999-1234",
    ],
)
def test_segredo_e_dado_pessoal_nao_viajam(description):
    with pytest.raises(ValueError):
        _skill(description=description)


def test_origem_com_token_opaco_nao_viaja():
    method = _method(origin="registro abcdefghijklmnopqrstuvwxyz0123456789ABCD")
    with pytest.raises(ValueError):
        export_method(
            method,
            description="Coloca midia",
            parameters=(IntentParameter(name="midia"),),
            intent_template="coloca {midia} no youtube",
        )


def test_segredo_embutido_no_passo_recusado_na_exportacao():
    method = crystallize(
        name="abrir-youtube",
        request_text="abrir youtube",
        platform="projector",
        steps=(
            MethodStep(
                action="open_url",
                target_kind="url",
                target="https://exemplo.com/maria@exemplo.com",
            ),
        ),
        postcondition="aberto",
    )
    with pytest.raises(ValueError):
        export_method(method, description="Abre pagina")


def test_placeholder_sem_parametro_declarado_recusado():
    with pytest.raises(ValueError, match="sem parâmetro declarado"):
        export_method(
            _method(),
            description="Coloca midia",
            intent_template="coloca {outra} no youtube",
        )


# --- Execução importada --------------------------------------------------


def test_execucao_importada_substitui_parametro_e_confere_condicoes():
    imported = import_skill(dumps(_skill()), target_platform="projector")
    seen = []
    result = execute_imported(
        imported,
        values={"midia": "galinha pintadinha"},
        run_step=lambda step: seen.append(step.target) or True,
        check_condition=lambda condition: True,
    )
    assert result.status == "executed"
    assert seen == [
        "https://www.youtube.com/results?search_query=galinha pintadinha"
    ]
    assert result.method.successes == 1
    assert result.model_called is False


def test_precondicao_falsa_nao_executa_nem_pune_confianca():
    imported = import_skill(dumps(_skill()), target_platform="phone")
    result = execute_imported(
        imported,
        values={"midia": "x"},
        run_step=lambda step: (_ for _ in ()).throw(AssertionError("não executa")),
        check_condition=lambda condition: False,
    )
    assert result.status == "precondition_failed"
    assert result.method.confidence == imported.method.confidence
    assert result.method.failures == 0


def test_valor_de_parametro_com_segredo_ou_tipo_errado_recusado():
    imported = import_skill(dumps(_skill()), target_platform="desktop")
    with pytest.raises(ValueError):
        execute_imported(
            imported,
            values={"midia": "minha senha e 1234"},
            run_step=lambda step: True,
            check_condition=lambda condition: True,
        )
    with pytest.raises(ValueError, match="obrigatório ausente"):
        execute_imported(
            imported,
            values={},
            run_step=lambda step: True,
            check_condition=lambda condition: True,
        )
    with pytest.raises(ValueError, match="não declarado"):
        execute_imported(
            imported,
            values={"midia": "x", "extra": "y"},
            run_step=lambda step: True,
            check_condition=lambda condition: True,
        )
