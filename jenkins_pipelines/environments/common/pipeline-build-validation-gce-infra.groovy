// Deploys the GCE infrastructure shared by the GCE build validation pipelines into an existing project:
// VPC networks with public, private and additional subnetworks, Cloud NAT, bastion and mirror.
// Hosts in the private subnetworks are reachable through the bastion only.
// dist.suse.de is not reachable from GCE: a libvirt mirror on suma-05 is filled with the testsuite repositories and the ones of
// a BYOS SUSE Multi-Linux Manager server on SLES 15 SP7, then rsynced to the GCE mirror through the bastion.
// With deploy_mirrors unset, only the networks and bastion are deployed.
def run(params) {
    if (load('jenkins_pipelines/environments/common/helpers/quiet-window.groovy').skipIfQuiet(manualWindow: 'MON 00:00-MON 05:00')) { return }
    def safe = load('jenkins_pipelines/environments/common/helpers/safe-step.groovy')
    ansiColor('xterm') {
        timestamps {
            env.resultdir = "${WORKSPACE}/results"
            env.resultdirbuild = "${resultdir}/${BUILD_NUMBER}"
            def local_mirror_dir = "${resultdir}/sumaform-local"
            def gce_infra_dir = "${resultdir}/sumaform-gce-infra"
            def ssh_option = '-o StrictHostKeyChecking=no -o ConnectTimeout=7200 -o ServerAliveInterval=60'
            def deploy_mirrors = params.deploy_mirrors as boolean
            // SCC credentials (TF_VAR_* exports) of the sumaform-secrets credential, needed by the local mirror, sourced from a temporary file
            def credInit = 'set +x; credFile=$(mktemp); echo "$SECRET_CONTENT" > "${credFile}"; chmod 600 "${credFile}"; . "${credFile}"; rm -f "${credFile}"; set -x'
            def withCreds = { Closure body ->
                withCredentials([string(credentialsId: 'sumaform-secrets', variable: 'SECRET_CONTENT')]) { body() }
            }

            def local_mirror_params = "--outputdir ${resultdir} --tf susemanager-ci/terracumber_config/tf_files/local_mirror.tf --gitfolder ${local_mirror_dir} --terraform-bin ${params.bin_path}"
            def gce_infra_params = "--outputdir ${resultdir} --tf susemanager-ci/terracumber_config/tf_files/gce_infra.tf --gitfolder ${gce_infra_dir} --terraform-bin ${params.bin_path}"
            if (params.deploy_parallelism) {
                local_mirror_params = "${local_mirror_params} --parallelism ${params.deploy_parallelism}"
                gce_infra_params = "${gce_infra_params} --parallelism ${params.deploy_parallelism}"
            }

            // Destroy what the last deployments created on this agent, using the states and tfvars they left in the workspace.
            // The server pipelines environments must be destroyed first, as they use the networks and subnetworks.
            if (params.destroy_environment) {
                if (!params.confirm_destroy) {
                    error("destroy_environment requires confirm_destroy to be checked too")
                }
                stage('Destroy environment') {
                    def dirs = [local_mirror_dir, gce_infra_dir].findAll { fileExists("${it}/terraform.tfstate") }
                    if (!dirs) {
                        error("No terraform state in ${local_mirror_dir} nor ${gce_infra_dir} on this agent: nothing to destroy")
                    }
                    dirs.each { tf_dir ->
                        withCreds {
                            sh "${credInit}; cd ${tf_dir}; ${params.bin_path} init; ${params.bin_path} destroy -auto-approve"
                        }
                        sh "rm -rf ${tf_dir}"
                    }
                    currentBuild.description = "infrastructure destroyed"
                }
                return
            }

            if (!params.allowed_IPS?.trim()) {
                error("allowed_IPS must not be empty: the SSH and HTTPS firewall rule needs source addresses")
            }
            if (!params.gce_project?.trim()) {
                error("gce_project must not be empty: this pipeline only deploys into an existing project")
            }

            try {
                stage('Clone terracumber, susemanager-ci and sumaform') {
                    sh "mkdir -p ${resultdir}"
                    git url: params.terracumber_gitrepo, branch: params.terracumber_ref
                    dir("susemanager-ci") {
                        checkout scm
                    }
                    if (deploy_mirrors) {
                        sh "./terracumber-cli ${local_mirror_params} --gitrepo ${params.sumaform_gitrepo} --gitref ${params.sumaform_ref} --runstep gitsync --sumaform-backend libvirt"
                    }
                    sh "./terracumber-cli ${gce_infra_params} --gitrepo ${params.sumaform_gitrepo} --gitref ${params.sumaform_ref} --runstep gitsync --sumaform-backend gce"
                }

                stage('Deploy infrastructure') {
                    def branches = [:]
                    if (deploy_mirrors) {
                        branches["create_local_mirror"] = {
                            stage("Create local mirror") {
                                // Testsuite repositories plus the ones of a server on BYOS SLES 15 SP7, as GCE has no SUSE Multi-Linux Manager images. x86_64 only
                                def repositories = sh(script: "cat ${local_mirror_dir}/salt/mirror/etc/minimum_repositories_testsuite.yaml", returnStdout: true)
                                repositories += "\n" + sh(script: "cat ${local_mirror_dir}/salt/mirror/etc/minimum_repositories_server52_byos.yaml", returnStdout: true)
                                writeFile file: "${local_mirror_dir}/salt/mirror/etc/minima-customize.yaml", text: repositories, encoding: "UTF-8"
                                // Its own VM on suma-05, not the one of the AWS infra pipeline
                                writeFile file: "${local_mirror_dir}/terraform.tfvars", text: "NAME_PREFIX = \"mirror-mu-gce-\"\n", encoding: "UTF-8"
                                // The local mirror is recreated at every run
                                withCreds {
                                    sh "${credInit}; export TERRAFORM=${params.bin_path}; export TERRAFORM_PLUGINS=${params.bin_plugins_path}; ./terracumber-cli ${local_mirror_params} --logfile ${resultdirbuild}/sumaform-mirror-local.log --init --taint '.*(domain|main_disk).*' --runstep provision --sumaform-backend libvirt"
                                }
                            }
                        }
                    }
                    branches["create_gce_infrastructure"] = {
                        stage("Create GCE infrastructure") {
                            // Fix issue where result folder is created at the same time by local mirror and GCE infrastructure
                            if (deploy_mirrors) {
                                sleep(30)
                            }
                            // GCE installs the public half of key_file on the instances
                            def public_key_file = "${gce_infra_dir}/key_file.pub"
                            sh "ssh-keygen -y -f ${params.key_file} > ${public_key_file}"
                            def gce_configuration = "PROJECT = \"${params.gce_project.trim()}\"\n" +
                                    "ZONE = \"${params.gce_zone}\"\n" +
                                    "MIRROR_ENABLED = ${deploy_mirrors}\n" +
                                    "NAME_PREFIX = \"${params.infra_name_prefix}\"\n" +
                                    "KEY_FILE = \"${params.key_file}\"\n" +
                                    "PUBLIC_KEY_FILE = \"${public_key_file}\"\n" +
                                    "ALLOWED_IPS = [\n"
                            params.allowed_IPS.split("\n").each { ip ->
                                if (ip.trim()) {
                                    gce_configuration += "    \"${ip.trim()}\",\n"
                                }
                            }
                            gce_configuration += "]\n"
                            writeFile file: "${gce_infra_dir}/terraform.tfvars", text: gce_configuration, encoding: "UTF-8"
                            // The GCE infrastructure is persistent: no taint, existing resources are kept and only updated
                            sh "export TERRAFORM=${params.bin_path}; export TERRAFORM_PLUGINS=${params.bin_plugins_path}; ./terracumber-cli ${gce_infra_params} --logfile ${resultdirbuild}/sumaform-gce-infra.log --init --runstep provision --sumaform-backend gce"
                        }
                    }
                    parallel(branches)
                }

                def bastion_hostname = sh(script: "jq -r '.outputs.bastion_public_name.value' ${gce_infra_dir}/terraform.tfstate", returnStdout: true).trim()
                currentBuild.description = "bastion: ${bastion_hostname}"

                stage("Sync local mirror to GCE mirror") {
                    if (!deploy_mirrors) {
                        echo "Mirrors not deployed, skipping"
                        return
                    }
                    def mirror_address_local = sh(script: "jq -r '.outputs.local_mirrors_public_ip.value[0][0]' ${local_mirror_dir}/terraform.tfstate", returnStdout: true).trim()
                    def mirror_hostname_gce = sh(script: "jq -r '.outputs.gce_mirrors_private_name.value[0]' ${gce_infra_dir}/terraform.tfstate", returnStdout: true).trim()
                    currentBuild.description = "mirror: ${mirror_hostname_gce}<br>bastion: ${bastion_hostname}"

                    // The local mirror reaches the GCE mirror through the bastion: its public IP must be in allowed_IPS
                    writeFile file: 'gce_ssh_config', encoding: "UTF-8", text: """\
                        Host *
                          User sumaform
                          IdentityFile /root/testing-suma.pem
                          StrictHostKeyChecking no
                          ServerAliveInterval 60
                        Host gce-mirror
                          HostName ${mirror_hostname_gce}
                          ProxyJump ${bastion_hostname}
                        """.stripIndent()

                    sh "ssh-keygen -R ${mirror_address_local} -f /home/jenkins/.ssh/known_hosts"
                    // Private half of the key the local mirror authorizes (SSH_KEY in local_mirror.tf): ssh refuses it unless private
                    def local_key = sh(script: "jq -r '.outputs.local_mirror_ssh_private_key.value' ${local_mirror_dir}/terraform.tfstate", returnStdout: true).trim()
                    sh "chmod 600 ${local_key}"
                    // IPv6 addresses need to be enclosed in [ ] to not be interpreted as hostnames by scp
                    def mirror_address_scp = mirror_address_local.contains(":") ? "[${mirror_address_local}]" : mirror_address_local
                    def local_ssh = "ssh ${ssh_option} -i ${local_key} root@${mirror_address_local}"
                    sh "scp ${ssh_option} -i ${local_key} ${params.key_file} root@${mirror_address_scp}:/root/testing-suma.pem"
                    sh "scp ${ssh_option} -i ${local_key} gce_ssh_config root@${mirror_address_scp}:/root/.ssh/config"
                    sh "${local_ssh} 'chmod 0400 /root/testing-suma.pem; chmod 0600 /root/.ssh/config; zypper -n in rsync'"
                    // Repositories under ibs/ and download/ibs/ are served from the root of the GCE mirror,
                    // as sumaform builds their URLs as http://<mirror>/SUSE/...
                    def rsync = "rsync -a --rsync-path=\"sudo rsync\""
                    sh "${local_ssh} '${rsync} --exclude=/ibs --exclude=/download/ibs /srv/mirror/ gce-mirror:/srv/mirror/'"
                    sh "${local_ssh} '[ ! -d /srv/mirror/ibs ] || ${rsync} /srv/mirror/ibs/ gce-mirror:/srv/mirror/'"
                    sh "${local_ssh} '[ ! -d /srv/mirror/download/ibs ] || ${rsync} /srv/mirror/download/ibs/ gce-mirror:/srv/mirror/'"
                }
            }
            finally {
                stage('Save TF state') {
                    safe.run('deploy-report') { sh "test -f ${env.WORKSPACE}/results/sumaform-gce-infra/tools/deploy_report/deploy_report.py && python3 ${env.WORKSPACE}/results/sumaform-gce-infra/tools/deploy_report/deploy_report.py --folder ${env.WORKSPACE}/results/${env.BUILD_NUMBER} --parallelism ${params.deploy_parallelism ?: 10} || true" }
                    archiveArtifacts artifacts: "results/sumaform-gce-infra/terraform.tfstate, results/sumaform-gce-infra/.terraform/**/*, results/${env.BUILD_NUMBER}/*-timings.jsonl, results/${env.BUILD_NUMBER}/*-deploy-report.txt, results/${env.BUILD_NUMBER}/*-graph.dot.gz", allowEmptyArchive: true
                }
                stage('Clean up old results') {
                    safe.run('clean-old-results') { sh "./clean-old-results -r ${resultdir}" }
                }
            }
        }
    }
}

return this
